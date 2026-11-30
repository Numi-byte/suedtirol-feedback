-- Baseline for the AWS deployment of the Südtirol feedback backend.
--
-- This is the schema the Supabase migrations in supabase/migrations produce
-- (up to 20261130120000), ported to plain PostgreSQL (Amazon RDS / Aurora):
--   * Supabase Auth is replaced by Microsoft Entra ID (MSAL). auth.users keeps
--     the same UUID identities so migrated data and permissions stay valid,
--     and auth.uid() reads the user the Java backend set for the transaction.
--   * Row level security policies for the PostgREST roles are not needed: the
--     database is reachable only by the backend, which enforces the same rules.
--     All permission checks inside the functions below are unchanged.
--   * Supabase Storage is replaced by Amazon S3; the backend verifies photo
--     size and type while uploading and passes them to register_feedback_photo.
--   * The portal owner is identified by e-mail (configured, default
--     Numair.Ahmed@sta.bz.it) instead of a hard-coded Supabase user id.

-- Functions are created in name order and may reference ones defined later.
set local check_function_bodies = false;

create schema if not exists auth;

create table auth.users (
  id uuid primary key default gen_random_uuid(),
  email text not null,
  display_name text,
  entra_object_id text,
  entra_tenant_id text,
  created_at timestamptz not null default now(),
  last_sign_in_at timestamptz,
  constraint users_email_length check (char_length(email) between 3 and 320)
);
create unique index users_email_lower_key on auth.users (lower(email));
create unique index users_entra_identity_key on auth.users (entra_tenant_id, entra_object_id) where entra_object_id is not null;

-- The backend runs every request in a transaction and sets app.user_id with
-- set_config(..., true), so it never leaks to another pooled request.
create function auth.uid() returns uuid language sql stable as $$
  select nullif(current_setting('app.user_id', true), '')::uuid
$$;

create table public.portal_settings (
  singleton boolean primary key default true check (singleton),
  owner_email text not null check (char_length(owner_email) between 3 and 320),
  updated_at timestamptz not null default now()
);
insert into public.portal_settings(owner_email) values ('${portalOwnerEmail}');

create function public.portal_owner_user_id() returns uuid
language sql stable security definer set search_path = public, pg_temp as $$
  select u.id from auth.users u join public.portal_settings s on s.singleton
  where lower(u.email) = lower(s.owner_email)
$$;

-- Photo upload capabilities are short-lived; the backend removes expired ones.
CREATE FUNCTION public.can_reply_to_feedback() RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
 select public.portal_has_access('feedback') and (public.is_portal_owner() or exists (
 select 1 from public.portal_staff where user_id=auth.uid() and is_active and can_view_feedback and can_reply_feedback));
$$;

CREATE FUNCTION public.capture_structured_test_feedback() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
declare captured integer;
begin
  insert into public.feedback_test_results (
    feedback_id, submitted_at, stop_place_id, stop_place_id_version,
    stop_place_name_de, stop_place_name_it, stop_place_name_en, municipality,
    stop_point_id, stop_point_ref, stop_point_number, stop_point_name_de, stop_point_name_it,
    transport_type, latitude, longitude, category_slugs,
    category_labels_de, category_labels_it, category_labels_en, severity, language
  )
  select feedback.id, feedback.created_at, places.id, places.id_version,
    places.name_de, places.name_it, places.name_en, places.municipality,
    points.id, points.point_ref, points.point_number, points.name_de, points.name_it,
    points.transport_type, points.latitude, points.longitude, issues.slugs,
    issues.labels_de, issues.labels_it, issues.labels_en, feedback.severity, feedback.language
  from public.stop_feedback feedback
  join public.stop_points points on points.id = feedback.stop_point_id and points.stop_place_id = feedback.bus_stop_id
  join public.bus_stops places on places.id = feedback.bus_stop_id
  cross join lateral (
    select array_agg(definitions.slug order by definitions.sort_order) as slugs,
      array_agg(definitions.label_de order by definitions.sort_order) as labels_de,
      array_agg(definitions.label_it order by definitions.sort_order) as labels_it,
      array_agg(definitions.label_en order by definitions.sort_order) as labels_en
    from public.stop_feedback_categories chosen
    join public.feedback_categories definitions on definitions.slug = chosen.category_slug
    where chosen.feedback_id = feedback.id
  ) issues
  where feedback.id = new.id;
  get diagnostics captured = row_count;
  if captured <> 1 then raise exception 'Unable to capture structured test feedback'; end if;
  return null;
end;
$$;

CREATE FUNCTION public.create_stop_point_feedback(p_stop_point_id uuid, p_categories text[], p_severity text, p_description text DEFAULT NULL::text, p_email text DEFAULT NULL::text, p_consent_to_contact boolean DEFAULT false, p_language text DEFAULT 'de'::text, p_upload_token uuid DEFAULT NULL::uuid, p_photo_extension text DEFAULT NULL::text) RETURNS uuid
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
declare place_id uuid; new_id uuid;
begin
  perform pg_advisory_xact_lock_shared(hashtext('feedback-form-configuration'));
  if p_upload_token is not null and not (select photos_enabled from public.feedback_form_settings where singleton) then raise exception 'Photo uploads are disabled'; end if;
  if coalesce(cardinality(p_categories), 0) not between 1 and 30 then raise exception 'Choose between 1 and 30 categories'; end if;
  if char_length(p_description) > 500 or char_length(p_email) > 320 then raise exception 'Report field too long'; end if;
  if (p_upload_token is null) <> (p_photo_extension is null)
    or (p_photo_extension is not null and p_photo_extension not in ('jpg', 'png', 'webp')) then
    raise exception 'Invalid photo capability';
  end if;
  if p_severity is not null and p_severity not in ('low', 'medium', 'high') then raise exception 'Invalid severity'; end if;
  if p_language is null or p_language not in ('de', 'it', 'en') then raise exception 'Invalid language'; end if;
  if p_consent_to_contact is null then raise exception 'Contact preference is required'; end if;
  if p_consent_to_contact and nullif(trim(p_email), '') is null then raise exception 'Email is required for contact'; end if;
  select points.stop_place_id into place_id from public.stop_points points
    join public.bus_stops places on places.id = points.stop_place_id
    where points.id = p_stop_point_id and places.is_published and places.archived_at is null
    for share of points, places;
  if place_id is null then raise exception 'Published stop point not found'; end if;
  if exists (select 1 from unnest(p_categories) as requested(slug) where not exists
    (select 1 from public.feedback_categories c where c.slug = requested.slug and c.is_active)) then raise exception 'Invalid category'; end if;
  insert into public.stop_feedback(bus_stop_id, stop_point_id, severity, description, email, consent_to_contact, language)
    values (place_id, p_stop_point_id, p_severity, nullif(trim(p_description), ''),
      case when p_consent_to_contact then nullif(trim(p_email), '') end, p_consent_to_contact, p_language)
    returning id into new_id;
  insert into public.stop_feedback_categories(feedback_id, category_slug)
    select new_id, slug from (select distinct unnest(p_categories) slug) chosen;
  if p_upload_token is not null then
    insert into public.feedback_upload_capabilities(feedback_id, storage_path)
    values (new_id, new_id::text || '/' || p_upload_token::text || '.' || p_photo_extension);
  end if;
  return new_id;
end;
$$;

CREATE FUNCTION public.feedback_icon_is_safe(p_icon jsonb) RETURNS boolean
    LANGUAGE plpgsql IMMUTABLE
    SET search_path TO 'public', 'pg_temp'
    AS $$
declare value jsonb; node_count integer;
begin
 if p_icon is null then return true; end if;
 if jsonb_typeof(p_icon)<>'object' or octet_length(p_icon::text)>32768 or jsonb_typeof(p_icon->'viewBox') is distinct from 'array' then return false; end if;
 if jsonb_array_length(p_icon->'viewBox')<>4 or jsonb_typeof(p_icon->'nodes') is distinct from 'array' then return false; end if;
 if jsonb_array_length(p_icon->'nodes') not between 1 and 64 then return false; end if;
 for value in select * from jsonb_array_elements(p_icon->'viewBox') loop
   if jsonb_typeof(value)<>'number' or abs((value#>>'{}')::numeric)>4096 then return false; end if;
 end loop;
 if (p_icon->'viewBox'->>2)::numeric<=0 or (p_icon->'viewBox'->>3)::numeric<=0 then return false; end if;
 if not public.feedback_icon_node_is_safe(jsonb_build_object('tag','svg','attrs',p_icon->'attrs','children',p_icon->'nodes'),0) then return false; end if;
 with recursive nodes as (
  select n as node from jsonb_array_elements(p_icon->'nodes') n
  union all select c from nodes cross join lateral jsonb_array_elements(nodes.node->'children') c
 ) select count(*) into node_count from nodes;
 return node_count<=64;
end;
$$;

CREATE FUNCTION public.feedback_icon_node_is_safe(p_node jsonb, p_depth integer) RETURNS boolean
    LANGUAGE plpgsql IMMUTABLE
    SET search_path TO 'public', 'pg_temp'
    AS $_$
declare tag text; allowed text[]; item record; value text; child jsonb;
begin
 if p_depth>8 or jsonb_typeof(p_node)<>'object' then return false; end if;
 tag:=p_node->>'tag';
 if tag is null or tag not in ('svg','g','path','circle','ellipse','rect','line','polyline','polygon') or (tag='svg' and p_depth<>0) then return false; end if;
 if exists(select 1 from jsonb_object_keys(p_node) k where k not in ('tag','attrs','children')) then return false; end if;
 if jsonb_typeof(p_node->'attrs') is distinct from 'object' or jsonb_typeof(p_node->'children') is distinct from 'array' then return false; end if;
 if tag not in ('g','svg') and jsonb_array_length(p_node->'children')>0 then return false; end if;
 allowed:=array['fill','stroke','strokeWidth','strokeLinecap','strokeLinejoin','fillRule','clipRule','opacity','fillOpacity','strokeOpacity','transform'] ||
 case tag when 'path' then array['d','pathLength'] when 'circle' then array['cx','cy','r'] when 'ellipse' then array['cx','cy','rx','ry']
 when 'rect' then array['x','y','width','height','rx','ry'] when 'line' then array['x1','y1','x2','y2'] when 'polyline' then array['points'] when 'polygon' then array['points'] else array[]::text[] end;
 for item in select * from jsonb_each(p_node->'attrs') loop
   if not(item.key=any(allowed)) or jsonb_typeof(item.value)<>'string' then return false; end if;
   value:=item.value#>>'{}';
   if char_length(value) not between 1 and 4096 then return false; end if;
   if item.key in ('fill','stroke') then if value not in ('none','currentColor') then return false; end if;
   elsif item.key='strokeLinecap' then if value not in ('butt','round','square') then return false; end if;
   elsif item.key='strokeLinejoin' then if value not in ('miter','round','bevel') then return false; end if;
   elsif item.key in ('fillRule','clipRule') then if value not in ('evenodd','nonzero') then return false; end if;
   elsif item.key='d' then if value !~ '^[MmLlHhVvCcSsQqTtAaZz0-9[:space:].,eE+\-]+$' then return false; end if;
   elsif item.key='transform' then if value !~ '^([[:space:]]*(matrix|translate|scale|rotate|skewX|skewY)\([0-9[:space:].,eE+\-]+\)[[:space:]]*)+$' then return false; end if;
   elsif value !~ '^[0-9[:space:].,eE+\-]+$' then return false;
   end if;
 end loop;
 for child in select * from jsonb_array_elements(p_node->'children') loop
   if not public.feedback_icon_node_is_safe(child,p_depth+1) then return false; end if;
 end loop;
 return true;
end;
$_$;

CREATE FUNCTION public.feedback_upload_path_is_valid(object_name text) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
  select (select photos_enabled from public.feedback_form_settings where singleton) and exists (
    select 1 from public.feedback_upload_capabilities capability
    where capability.storage_path = object_name and capability.expires_at > now()
      and not exists (select 1 from public.stop_feedback_photos photo where photo.feedback_id = capability.feedback_id)
  );
$$;

CREATE FUNCTION public.fill_missing_stop_municipalities(p_rows jsonb) RETURNS jsonb
    LANGUAGE plpgsql
    SET search_path TO 'public', 'pg_temp'
    AS $_$
declare item record; current_stop public.bus_stops%rowtype; changed integer:=0; details jsonb:='[]'::jsonb; reason text;
begin
  if not public.portal_has_access('database') then raise exception 'Database access required' using errcode='42501'; end if;
  if p_rows is null or jsonb_typeof(p_rows)<>'array' or jsonb_array_length(p_rows) not between 1 and 250 then raise exception 'A batch must contain 1–250 stops'; end if;
  for item in select * from jsonb_to_recordset(p_rows) as r(id uuid,source_id text,municipality_de text,municipality_it text) loop
    if item.id is null or item.source_id is null or item.source_id !~ '^it:22021:[^[:space:](),]+$'
      or nullif(btrim(item.municipality_de),'') is null or nullif(btrim(item.municipality_it),'') is null
      or char_length(item.municipality_de)>200 or char_length(item.municipality_it)>200 then raise exception 'Invalid municipality batch'; end if;
    select * into current_stop from public.bus_stops s where s.id=item.id for update;
    reason:=null;
    if not found then reason:='stop_not_found';
    elsif substring(current_stop.id_version from '^\(it:apb:StopPlace:(it:22021:[^[:space:](),]+),[^()]+\)$') is distinct from item.source_id then reason:='source_changed';
    elsif btrim(current_stop.municipality_de)<>'' and btrim(current_stop.municipality_it)<>'' then reason:='already_complete';
    elsif (btrim(current_stop.municipality_de)<>'' and btrim(current_stop.municipality_de)<>item.municipality_de)
      or (btrim(current_stop.municipality_it)<>'' and btrim(current_stop.municipality_it)<>item.municipality_it) then reason:='existing_translation_conflict';
    end if;
    if reason is not null then details:=details||jsonb_build_array(jsonb_build_object('id',item.id,'sourceId',item.source_id,'reason',reason)); continue; end if;
    update public.bus_stops set
      municipality_de=case when btrim(municipality_de)='' then item.municipality_de else municipality_de end,
      municipality_it=case when btrim(municipality_it)='' then item.municipality_it else municipality_it end,
      municipality=case when btrim(municipality)='' then item.municipality_it else municipality end,
      updated_at=now() where id=item.id;
    changed:=changed+1;
  end loop;
  return jsonb_build_object('updated',changed,'details',details);
end;
$_$;

CREATE FUNCTION public.get_feedback_form_config() RETURNS jsonb
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
 select jsonb_build_object('photos_enabled',s.photos_enabled,'max_photo_bytes',s.max_photo_bytes,
 'categories',(select coalesce(jsonb_agg(jsonb_build_object('slug',c.slug,'label_de',c.label_de,'label_it',c.label_it,'label_en',c.label_en,'sort_order',c.sort_order,'is_active',c.is_active,'icon',c.icon) order by c.sort_order),'[]'::jsonb) from public.feedback_categories c))
 from public.feedback_form_settings s where singleton;
$$;

CREATE FUNCTION public.get_portal_access() RETURNS jsonb
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
 select jsonb_build_object('users',public.is_portal_owner(),'feedbackSettings',public.portal_has_access('feedbackSettings'),
 'stops',public.portal_has_access('stops'),'database',public.portal_has_access('database'),'feedback',public.portal_has_access('feedback'));
$$;

CREATE FUNCTION public.get_published_stop_point(p_stop_point_id uuid) RETURNS TABLE(id uuid, stop_place_id uuid, point_number text, name_de text, name_it text, transport_type text, place_name_de text, place_name_it text, place_name_en text, municipality text, municipality_de text, municipality_it text)
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
  select points.id, points.stop_place_id, points.point_number, points.name_de, points.name_it,
    points.transport_type, places.name_de, places.name_it, places.name_en,
    places.municipality, places.municipality_de, places.municipality_it
  from public.stop_points points join public.bus_stops places on places.id = points.stop_place_id
  where points.id = p_stop_point_id and places.is_published and places.archived_at is null;
$$;

CREATE FUNCTION public.import_efa_stop_place_batch(p_rows jsonb) RETURNS integer
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $_$
declare
  r record;
  matches uuid[];
  affected integer := 0;
begin
  if not public.portal_has_access('stops') then raise exception 'Staff access required' using errcode = '42501'; end if;
  if p_rows is null or jsonb_typeof(p_rows) <> 'array' then
    raise exception 'An EFA batch must be an array';
  end if;
  if jsonb_array_length(p_rows) not between 1 and 250 then
    raise exception 'An EFA batch must contain between 1 and 250 stops';
  end if;
  -- Serialize identity lookup and insertion against all other stop writers,
  -- including CSV imports, to prevent a race creating a second place.
  lock table public.bus_stops in share row exclusive mode;
  for r in select * from jsonb_to_recordset(p_rows) as x(
    id_version text, stop_id text, name_it text,
    latitude double precision, longitude double precision
  ) loop
    if r.id_version is null or r.id_version !~ '^\(it:apb:StopPlace:it:22021:[^[:space:](),]+,any\)$'
      or (r.stop_id is not null and nullif(trim(r.stop_id), '') is null)
      or nullif(trim(r.name_it), '') is null
      or r.latitude is null or not (r.latitude between -90 and 90)
      or r.longitude is null or not (r.longitude between -180 and 180)
    then raise exception 'Invalid EFA stop data'; end if;

    -- Match the complete source reference, ignoring only its version. Existing
    -- CSV private codes are retained; stopId is stored separately as stop_id.
    select array_agg(id) into matches from public.bus_stops
    where split_part(trim(both '()' from id_version), ',', 1) =
          split_part(trim(both '()' from r.id_version), ',', 1)
       or (nullif(trim(id_version), '') is null
           and (stop_id = trim(r.stop_id) or stop_code = trim(r.stop_id)));
    if coalesce(cardinality(matches), 0) > 1 then
      raise exception 'Multiple existing stops match EFA place %. Resolve duplicates before retrying.', r.id_version;
    end if;
    if cardinality(matches) = 1 then
      if exists (select 1 from public.bus_stops where id = matches[1] and (
        (nullif(trim(id_version), '') is not null and split_part(trim(both '()' from id_version), ',', 1) <>
          split_part(trim(both '()' from r.id_version), ',', 1))
      )) then raise exception 'Conflicting source identity for EFA place %.', r.id_version; end if;
      update public.bus_stops set
        id_version = r.id_version, stop_id = coalesce(trim(r.stop_id), stop_id), name_it = trim(r.name_it),
        latitude = r.latitude, longitude = r.longitude,
        is_published = false, updated_at = now()
      where id = matches[1];
    else
      insert into public.bus_stops (
        id_version, stop_id, stop_code, name_it, name_de, name_en,
        latitude, longitude, municipality, is_published, created_by
      ) values (
        r.id_version, trim(r.stop_id), null, trim(r.name_it), '', '',
        r.latitude, r.longitude, '', false, auth.uid()
      );
    end if;
    affected := affected + 1;
  end loop;
  return affected;
end;
$_$;

CREATE FUNCTION public.import_stop_place_batch(p_rows jsonb, p_published boolean) RETURNS integer
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
declare
  affected integer;
begin
  if not public.portal_has_access('stops') then raise exception 'Staff access required' using errcode = '42501'; end if;
  if p_rows is null or jsonb_typeof(p_rows) <> 'array' then
    raise exception 'An import batch must be an array';
  end if;
  if jsonb_array_length(p_rows) not between 1 and 250 then
    raise exception 'An import batch must contain between 1 and 250 stops';
  end if;
  if exists (
    select 1 from jsonb_to_recordset(p_rows) as r(
      name_de text, name_it text, name_en text, stop_code text, id_version text,
      publication_timestamp timestamptz, latitude double precision, longitude double precision
    ) where nullif(trim(name_de), '') is null or nullif(trim(name_it), '') is null
      or nullif(trim(name_en), '') is null or nullif(trim(stop_code), '') is null
      or nullif(trim(id_version), '') is null or publication_timestamp is null
      or not isfinite(publication_timestamp)
      or latitude is null or longitude is null
      or not (latitude between -90 and 90) or not (longitude between -180 and 180)
  ) then raise exception 'The import batch contains invalid stop data'; end if;

  insert into public.bus_stops as existing (
    name_de, name_it, name_en, stop_code, id_version, publication_timestamp,
    latitude, longitude, municipality, is_published, created_by
  )
  select name_de, name_it, name_en, stop_code, id_version, publication_timestamp,
    latitude, longitude, '', coalesce(p_published, false), auth.uid()
  from (
    select distinct on (trim(stop_code))
      trim(name_de) as name_de, trim(name_it) as name_it, trim(name_en) as name_en,
      trim(stop_code) as stop_code, trim(id_version) as id_version,
      publication_timestamp, latitude, longitude
    from jsonb_to_recordset(p_rows) as r(
      name_de text, name_it text, name_en text, stop_code text, id_version text,
      publication_timestamp timestamptz, latitude double precision, longitude double precision
    )
    order by trim(stop_code), publication_timestamp desc
  ) as latest
  on conflict (stop_code) do update set
    name_de = excluded.name_de, name_it = excluded.name_it, name_en = excluded.name_en,
    id_version = excluded.id_version, publication_timestamp = excluded.publication_timestamp,
    latitude = excluded.latitude, longitude = excluded.longitude, updated_at = now()
  where existing.publication_timestamp is null
    or excluded.publication_timestamp > existing.publication_timestamp;
  get diagnostics affected = row_count;
  return affected;
end;
$$;

CREATE FUNCTION public.import_stop_point_batch(p_rows jsonb) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
declare
  item record;
  parent_id uuid;
  parent_ref text;
  parent_count integer;
  imported integer := 0;
  unmatched integer := 0;
  errors jsonb := '[]'::jsonb;
begin
  if not public.portal_has_access('stops') then raise exception 'Staff access required' using errcode = '42501'; end if;
  if p_rows is null or jsonb_typeof(p_rows) <> 'array' then raise exception 'An import batch must be an array'; end if;
  if jsonb_array_length(p_rows) not between 1 and 250 then
    raise exception 'An import batch must contain between 1 and 250 points';
  end if;
  for item in select * from jsonb_to_recordset(p_rows) as r(
    id_version text, point_number text, latitude double precision, longitude double precision, name_de text, name_it text
  ) loop
    parent_ref := public.stop_point_parent_ref(item.id_version);
    if parent_ref is null or nullif(trim(item.point_number), '') is null
      or nullif(trim(item.name_de), '') is null or nullif(trim(item.name_it), '') is null
      or item.latitude is null or item.longitude is null
      or not (item.latitude between -90 and 90) or not (item.longitude between -180 and 180)
    then raise exception 'The import batch contains invalid point data'; end if;

    select count(*), (array_agg(id))[1] into parent_count, parent_id
    from public.bus_stops
    where split_part(trim(both '()' from id_version), ',', 1) = parent_ref;
    if parent_count <> 1 then
      unmatched := unmatched + 1;
      errors := errors || jsonb_build_array(format('%s: %s matching stop places for %s. Import the stop place first or resolve duplicate place identifiers.',
        item.id_version, parent_count, parent_ref));
      continue;
    end if;

    insert into public.stop_points as existing (
      stop_place_id, point_ref, id_version, point_number, latitude, longitude, name_de, name_it, created_by
    ) values (
      parent_id, split_part(trim(both '()' from item.id_version), ',', 1), trim(item.id_version),
      trim(item.point_number), item.latitude, item.longitude, trim(item.name_de), trim(item.name_it), auth.uid()
    ) on conflict (point_ref) do update set
      stop_place_id = excluded.stop_place_id, id_version = excluded.id_version,
      point_number = excluded.point_number, latitude = excluded.latitude, longitude = excluded.longitude,
      name_de = excluded.name_de, name_it = excluded.name_it, updated_at = now();
    imported := imported + 1;
  end loop;
  return jsonb_build_object('imported', imported, 'unmatched', unmatched, 'errors', errors);
end;
$$;

CREATE FUNCTION public.is_portal_owner() RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
  select coalesce(auth.uid() = public.portal_owner_user_id(), false);
$$;

CREATE FUNCTION public.is_portal_staff() RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
 select public.portal_has_access('stops') or public.portal_has_access('database')
   or public.portal_has_access('feedback') or public.portal_has_access('feedbackSettings');
$$;

CREATE FUNCTION public.list_portal_users(p_page integer DEFAULT 1, p_search text DEFAULT ''::text) RETURNS TABLE(user_id uuid, email text, created_at timestamp with time zone, is_active boolean, can_manage_stops boolean, can_manage_database boolean, can_view_feedback boolean, can_manage_feedback boolean, can_reply_feedback boolean, is_owner boolean)
    LANGUAGE plpgsql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
  if not public.is_portal_owner() then raise exception 'Owner access required' using errcode = '42501'; end if;
  if p_page is null or p_page < 1 or p_page > 10000 or char_length(p_search) > 200 then raise exception 'Invalid page or search'; end if;
  return query select u.id,u.email::text,u.created_at,
    coalesce(s.is_active,false),coalesce(s.can_manage_stops,false),coalesce(s.can_manage_database,false),coalesce(s.can_view_feedback,false),coalesce(s.can_manage_feedback,false),coalesce(s.can_reply_feedback,false),
    coalesce(u.id = public.portal_owner_user_id(), false)
  from auth.users u left join public.portal_staff s on s.user_id=u.id
  where coalesce(u.email,'') ilike '%' || replace(replace(replace(coalesce(p_search,''),'\','\\'),'%','\%'),'_','\_') || '%'
  order by u.created_at desc,u.id limit 26 offset (p_page-1)*25;
end;
$$;

CREATE FUNCTION public.list_public_stop_point_threads(p_stop_point_id uuid) RETURNS TABLE(feedback_id uuid, submitted_at timestamp with time zone, category_slugs text[], reply_body text, replied_at timestamp with time zone)
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
  with recent as materialized (
    select feedback.id, feedback.created_at
    from public.stop_feedback feedback
    join public.stop_points points on points.id = feedback.stop_point_id and points.stop_place_id = feedback.bus_stop_id
    join public.bus_stops places on places.id = points.stop_place_id
    where points.id = p_stop_point_id and places.is_published and places.archived_at is null
    order by feedback.created_at desc, feedback.id desc limit 100
  )
  select recent.id, recent.created_at, array_agg(categories.category_slug order by definitions.sort_order), replies.body, replies.updated_at
  from recent
  join public.stop_feedback_categories categories on categories.feedback_id = recent.id
  join public.feedback_categories definitions on definitions.slug = categories.category_slug
  left join public.feedback_replies replies on replies.feedback_id = recent.id
  group by recent.id, recent.created_at, replies.body, replies.updated_at
  order by recent.created_at desc, recent.id desc;
$$;

CREATE FUNCTION public.list_published_stop_points(p_stop_place_id uuid) RETURNS TABLE(id uuid, point_number text, latitude double precision, longitude double precision, name_de text, name_it text, transport_type text)
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
  select points.id, points.point_number, points.latitude, points.longitude, points.name_de, points.name_it, points.transport_type
  from public.stop_points points join public.bus_stops places on places.id = points.stop_place_id
  where places.id = p_stop_place_id and places.is_published and places.archived_at is null
  order by points.point_number, points.id;
$$;

CREATE FUNCTION public.list_published_stop_search() RETURNS TABLE(id uuid, name_de text, name_it text, name_en text, municipality text, latitude double precision, longitude double precision, is_accessible boolean, feedback_count bigint, municipality_de text, municipality_it text, point_search jsonb)
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
 select s.*,coalesce((select jsonb_agg(distinct jsonb_build_object('name_de',p.name_de,'name_it',p.name_it,'point_number',p.point_number))
 from public.stop_points p where p.stop_place_id=s.id),'[]'::jsonb)
 from public.list_published_stops_with_feedback_count() s;
$$;

CREATE FUNCTION public.list_published_stops_with_feedback_count() RETURNS TABLE(id uuid, name_de text, name_it text, name_en text, municipality text, latitude double precision, longitude double precision, is_accessible boolean, feedback_count bigint, municipality_de text, municipality_it text)
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
  select stops.id, stops.name_de, stops.name_it, stops.name_en,
    stops.municipality, stops.latitude, stops.longitude, stops.is_accessible,
    count(feedback.id), stops.municipality_de, stops.municipality_it
  from public.bus_stops stops
  left join public.stop_feedback feedback on feedback.bus_stop_id = stops.id
  where stops.is_published and stops.archived_at is null
  group by stops.id;
$$;

CREATE FUNCTION public.list_stops_missing_municipality(p_after uuid DEFAULT NULL::uuid, p_limit integer DEFAULT 250) RETURNS TABLE(id uuid, id_version text, name_it text, municipality_de text, municipality_it text)
    LANGUAGE plpgsql STABLE
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
  if not public.portal_has_access('database') then raise exception 'Database access required' using errcode='42501'; end if;
  if p_limit is null or p_limit not between 1 and 250 then raise exception 'Invalid page size'; end if;
  return query select s.id,s.id_version,s.name_it,s.municipality_de,s.municipality_it from public.bus_stops s
    where s.municipality_names_missing and (p_after is null or s.id>p_after)
    order by s.id limit p_limit;
end;
$$;

CREATE FUNCTION public.portal_has_access(p_section text) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
 select p_section in ('users','stops','database','feedback','feedbackSettings') and (
   public.is_portal_owner() or exists (
     select 1 from public.portal_staff where user_id=auth.uid() and is_active and
       case p_section when 'stops' then can_manage_stops when 'database' then can_manage_database
         when 'feedback' then can_view_feedback when 'feedbackSettings' then can_manage_feedback else false end
   )
 );
$$;

CREATE FUNCTION public.record_portal_user_event(p_user_id uuid, p_event text) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
  if not public.is_portal_owner() then raise exception 'Owner access required' using errcode = '42501'; end if;
  insert into public.portal_user_management_events(actor_id,target_id,event) values(auth.uid(),p_user_id,p_event);
end;
$$;

CREATE FUNCTION public.register_feedback_photo(p_feedback_id uuid, p_storage_path text, p_size_bytes bigint, p_mime_type text) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
  perform pg_advisory_xact_lock_shared(hashtext('feedback-form-configuration'));
  if not (select photos_enabled from public.feedback_form_settings where singleton) then raise exception 'Photo uploads are disabled'; end if;
  -- Serialize registrations for a report, including simultaneous requests.
  perform 1 from public.feedback_upload_capabilities
    where feedback_id = p_feedback_id and storage_path = p_storage_path and expires_at > now()
    for update;
  if not found then raise exception 'Invalid or expired photo capability' using errcode = '42501'; end if;
  if exists (select 1 from public.stop_feedback_photos where feedback_id = p_feedback_id and storage_path = p_storage_path) then return; end if;
  if exists (select 1 from public.stop_feedback_photos where feedback_id = p_feedback_id) then raise exception 'A report may have only one photo'; end if;
  if p_size_bytes is null or p_mime_type is null or not exists (select 1 from public.feedback_form_settings s where s.singleton and p_size_bytes between 1 and s.max_photo_bytes) or p_mime_type not in ('image/jpeg','image/png','image/webp') then raise exception 'Photo does not meet the current size/type policy'; end if;
  insert into public.stop_feedback_photos(feedback_id, storage_path) values (p_feedback_id, p_storage_path);
end;
$$;

CREATE FUNCTION public.reorder_feedback_categories(p_slugs text[], p_expected_slugs text[]) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
declare current_order text[]; all_slugs text[];
begin
 if not public.portal_has_access('feedbackSettings') then raise exception 'Feedback management access required' using errcode='42501'; end if;
 perform pg_advisory_xact_lock(hashtext('feedback-form-configuration'));
 select array_agg(slug order by sort_order),array_agg(slug order by slug) into current_order,all_slugs from public.feedback_categories;
 if p_expected_slugs is distinct from current_order then
   raise exception 'Categories changed. Close and reopen the order editor before saving again.' using errcode='40001';
 end if;
 if p_slugs is null or array_ndims(p_slugs)<>1 or cardinality(p_slugs) not between 1 and 50
   or (select array_agg(slug order by slug) from unnest(p_slugs) as requested(slug)) is distinct from all_slugs then
   raise exception 'Supply each category exactly once';
 end if;
 if p_slugs=current_order then return; end if;
 set constraints feedback_categories_sort_order_key deferred;
 update public.feedback_categories c set sort_order=requested.position
   from unnest(p_slugs) with ordinality as requested(slug,position) where c.slug=requested.slug;
 set constraints feedback_categories_sort_order_key immediate;
 insert into public.feedback_configuration_events(actor_id,operation) values(auth.uid(),'categories_reordered');
end;
$$;

CREATE FUNCTION public.reply_to_feedback(p_feedback_id uuid, p_body text) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
  if not public.can_reply_to_feedback() then raise exception 'Reply access required' using errcode='42501'; end if;
  if nullif(trim(p_body), '') is null or char_length(trim(p_body)) > 2000 then
    raise exception 'Reply must contain between 1 and 2000 characters';
  end if;
  if not exists (select 1 from public.stop_feedback where id = p_feedback_id) then
    raise exception 'Feedback not found';
  end if;

  insert into public.feedback_replies (feedback_id, body, author_id)
  values (p_feedback_id, trim(p_body), auth.uid())
  on conflict (feedback_id) do update
    set body = excluded.body, author_id = excluded.author_id, updated_at = now();
end;
$$;

CREATE FUNCTION public.require_feedback_stop_point() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
  if new.stop_point_id is null then raise exception 'Select a stop point before submitting feedback'; end if;
  return new;
end;
$$;

CREATE FUNCTION public.save_feedback_category(p_slug text, p_label_de text, p_label_it text, p_label_en text, p_active boolean, p_position integer, p_icon jsonb DEFAULT NULL::jsonb, p_replace_icon boolean DEFAULT false) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $_$
declare existed boolean; total integer; was_active boolean;
begin
 if not public.portal_has_access('feedbackSettings') then raise exception 'Feedback management access required' using errcode='42501'; end if;
 perform pg_advisory_xact_lock(hashtext('feedback-form-configuration'));
 -- Ordinary edits preserve the latest saved order; new categories append.
 if p_position is null then
   select sort_order into p_position from public.feedback_categories where slug=p_slug;
   if not found then select count(*)+1 into p_position from public.feedback_categories; end if;
 end if;
 if p_slug is null or p_slug !~ '^[a-z][a-z0-9_]{0,63}$' or p_active is null or p_position is null or p_position not between 1 and 50
   or nullif(btrim(p_label_de),'') is null or nullif(btrim(p_label_it),'') is null or nullif(btrim(p_label_en),'') is null
   or char_length(p_label_de)>160 or char_length(p_label_it)>160 or char_length(p_label_en)>160 then raise exception 'Valid slug, three labels and a position (1–50) are required'; end if;
 if p_replace_icon is null or not public.feedback_icon_is_safe(p_icon) then raise exception 'Invalid icon data'; end if;
 select is_active into was_active from public.feedback_categories where slug=p_slug;
 existed:=found;
 select count(*) into total from public.feedback_categories;
 if not existed and total>=50 then raise exception 'At most 50 category definitions are supported'; end if;
 if p_active and not coalesce(was_active,false) and (select count(*) from public.feedback_categories where is_active)>=30 then raise exception 'At most 30 categories may be active'; end if;
 if not p_active and coalesce(was_active,false) and (select count(*) from public.feedback_categories where is_active)<=1 then raise exception 'Keep at least one active category'; end if;
 set constraints feedback_categories_sort_order_key deferred;
 insert into public.feedback_categories(slug,label_de,label_it,label_en,is_active,sort_order,icon)
 values(p_slug,btrim(p_label_de),btrim(p_label_it),btrim(p_label_en),p_active,1000,case when p_replace_icon then p_icon else null end)
 on conflict(slug) do update set label_de=excluded.label_de,label_it=excluded.label_it,label_en=excluded.label_en,is_active=excluded.is_active,
 icon=case when p_replace_icon then p_icon else public.feedback_categories.icon end;
 select count(*) into total from public.feedback_categories;
 p_position:=least(p_position,total);
 with ranked as (select slug,row_number() over(order by sort_order,slug) as rn from public.feedback_categories where slug<>p_slug)
 update public.feedback_categories c set sort_order=case when r.rn>=p_position then r.rn+1 else r.rn end from ranked r where c.slug=r.slug;
 update public.feedback_categories set sort_order=p_position where slug=p_slug;
 set constraints feedback_categories_sort_order_key immediate;
 insert into public.feedback_configuration_events(actor_id,category_slug,operation) values(auth.uid(),p_slug,case when existed then 'category_updated' else 'category_created' end);
end;
$_$;

CREATE FUNCTION public.set_feedback_photo_settings(p_enabled boolean, p_max_bytes integer) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
 if not public.portal_has_access('feedbackSettings') then raise exception 'Feedback management access required' using errcode='42501'; end if;
 perform pg_advisory_xact_lock(hashtext('feedback-form-configuration'));
 if p_enabled is null or p_max_bytes is null or p_max_bytes not between 65536 and 10485760 then raise exception 'Photo size must be between 64 KiB and 10 MiB'; end if;
 update public.feedback_form_settings set photos_enabled=p_enabled,max_photo_bytes=p_max_bytes,updated_by=auth.uid(),updated_at=now() where singleton;
 insert into public.feedback_configuration_events(actor_id,operation) values(auth.uid(),'photo_settings');
end;
$$;

CREATE FUNCTION public.set_portal_user_access(p_user_id uuid, p_active boolean, p_stops boolean, p_database boolean, p_feedback boolean) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
 if not public.is_portal_owner() then raise exception 'Owner access required' using errcode='42501'; end if;
 perform public.set_portal_user_access(p_user_id,p_active,p_stops,p_database,p_feedback,
   coalesce((select can_manage_feedback from public.portal_staff where user_id=p_user_id),false));
end;
$$;

CREATE FUNCTION public.set_portal_user_access(p_user_id uuid, p_active boolean, p_stops boolean, p_database boolean, p_feedback boolean, p_feedback_settings boolean) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
 if not public.is_portal_owner() then raise exception 'Owner access required' using errcode='42501'; end if;
 perform public.set_portal_user_access(p_user_id,p_active,p_stops,p_database,p_feedback,p_feedback_settings,
 p_feedback and coalesce((select can_reply_feedback from public.portal_staff where user_id=p_user_id),false));
end;
$$;

CREATE FUNCTION public.set_portal_user_access(p_user_id uuid, p_active boolean, p_stops boolean, p_database boolean, p_feedback boolean, p_feedback_settings boolean, p_reply_feedback boolean) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
 if not public.is_portal_owner() then raise exception 'Owner access required' using errcode='42501'; end if;
 if p_user_id = public.portal_owner_user_id() then raise exception 'Owner access cannot be changed'; end if;
 if p_user_id is null or p_active is null or p_stops is null or p_database is null or p_feedback is null or p_feedback_settings is null or p_reply_feedback is null then raise exception 'All access settings are required'; end if;
 if p_active and not (p_stops or p_database or p_feedback or p_feedback_settings) then raise exception 'Choose at least one section for an active account'; end if;
 if p_reply_feedback and not p_feedback then raise exception 'Reply access requires feedback access'; end if;
 insert into public.portal_staff(user_id,is_active,can_manage_stops,can_manage_database,can_view_feedback,can_manage_feedback,can_reply_feedback)
 values(p_user_id,p_active,p_stops,p_database,p_feedback,p_feedback_settings,p_reply_feedback)
 on conflict(user_id) do update set is_active=excluded.is_active,can_manage_stops=excluded.can_manage_stops,
 can_manage_database=excluded.can_manage_database,can_view_feedback=excluded.can_view_feedback,can_manage_feedback=excluded.can_manage_feedback,can_reply_feedback=excluded.can_reply_feedback;
 perform public.record_portal_user_event(p_user_id,'access_updated');
end;
$$;

CREATE FUNCTION public.stop_point_parent_ref(p_id_version text) RETURNS text
    LANGUAGE sql IMMUTABLE STRICT
    SET search_path TO 'public', 'pg_temp'
    AS $_$
  select parts[1] || ':StopPlace:' || parts[2] || ':' || parts[3] || ':' || parts[4]
  from regexp_match(trim(p_id_version),
    '^\(([^(),]+):ScheduledStopPoint:([^:(),]+):([^:(),]+):([^:(),]+):([^:(),]+):([^:(),]+),([^(),]+)\)$') as match(parts);
$_$;

CREATE FUNCTION public.update_feedback_status(p_feedback_id uuid, p_status text) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public', 'pg_temp'
    AS $$
begin
  if not public.portal_has_access('feedback') then raise exception 'Staff access required' using errcode = '42501'; end if;
  if p_status not in ('new', 'in_review', 'resolved', 'dismissed') then raise exception 'Invalid status'; end if;

  update public.stop_feedback
  set status = p_status,
      reviewed_at = case when p_status = 'new' then null else now() end,
      reviewed_by = case when p_status = 'new' then null else auth.uid() end,
      updated_at = now()
  where id = p_feedback_id;

  if not found then raise exception 'Feedback not found'; end if;
end;
$$;

CREATE TABLE public.bus_stops (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    name_de text NOT NULL,
    name_it text NOT NULL,
    name_en text NOT NULL,
    municipality text NOT NULL,
    latitude double precision NOT NULL,
    longitude double precision NOT NULL,
    stop_code text,
    is_accessible boolean DEFAULT false NOT NULL,
    is_published boolean DEFAULT true NOT NULL,
    created_by uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    archived_at timestamp with time zone,
    id_version text,
    publication_timestamp timestamp with time zone,
    stop_id text,
    municipality_de text DEFAULT ''::text NOT NULL,
    municipality_it text DEFAULT ''::text NOT NULL,
    municipality_names_missing boolean GENERATED ALWAYS AS (((btrim(municipality_de) = ''::text) OR (btrim(municipality_it) = ''::text))) STORED,
    CONSTRAINT bus_stops_latitude_check CHECK (((latitude >= ('-90'::integer)::double precision) AND (latitude <= (90)::double precision))),
    CONSTRAINT bus_stops_longitude_check CHECK (((longitude >= ('-180'::integer)::double precision) AND (longitude <= (180)::double precision))),
    CONSTRAINT bus_stops_municipality_pair_check CHECK ((((btrim(municipality_de) = ''::text) AND (btrim(municipality_it) = ''::text)) OR ((btrim(municipality_de) <> ''::text) AND (btrim(municipality_it) <> ''::text)))),
    CONSTRAINT bus_stops_name_it_check CHECK ((char_length(TRIM(BOTH FROM name_it)) > 0))
);

CREATE TABLE public.feedback_categories (
    slug text NOT NULL,
    sort_order smallint NOT NULL,
    label_de text NOT NULL,
    label_it text NOT NULL,
    label_en text NOT NULL,
    is_active boolean DEFAULT true NOT NULL,
    icon jsonb,
    CONSTRAINT feedback_categories_sort_order_check CHECK ((sort_order > 0)),
    CONSTRAINT feedback_category_icon_size CHECK (((icon IS NULL) OR ((jsonb_typeof(icon) = 'object'::text) AND (octet_length((icon)::text) <= 32768)))),
    CONSTRAINT feedback_category_labels_length CHECK ((((char_length(btrim(label_de)) >= 1) AND (char_length(btrim(label_de)) <= 160)) AND ((char_length(btrim(label_it)) >= 1) AND (char_length(btrim(label_it)) <= 160)) AND ((char_length(btrim(label_en)) >= 1) AND (char_length(btrim(label_en)) <= 160)))),
    CONSTRAINT feedback_category_slug_format CHECK ((slug ~ '^[a-z][a-z0-9_]{0,63}$'::text))
);

CREATE TABLE public.feedback_configuration_events (
    id bigint NOT NULL,
    actor_id uuid NOT NULL,
    category_slug text,
    operation text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE public.feedback_configuration_events ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.feedback_configuration_events_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE public.feedback_form_settings (
    singleton boolean DEFAULT true NOT NULL,
    photos_enabled boolean DEFAULT true NOT NULL,
    max_photo_bytes integer DEFAULT 10485760 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by uuid,
    CONSTRAINT feedback_form_settings_max_photo_bytes_check CHECK (((max_photo_bytes >= 65536) AND (max_photo_bytes <= 10485760))),
    CONSTRAINT feedback_form_settings_singleton_check CHECK (singleton)
);

CREATE TABLE public.feedback_replies (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    feedback_id uuid NOT NULL,
    body text NOT NULL,
    author_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT feedback_replies_body_check CHECK (((char_length(TRIM(BOTH FROM body)) >= 1) AND (char_length(TRIM(BOTH FROM body)) <= 2000)))
);

CREATE TABLE public.feedback_test_results (
    feedback_id uuid NOT NULL,
    test_phase text DEFAULT 'official_testing'::text NOT NULL,
    submitted_at timestamp with time zone NOT NULL,
    captured_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    stop_place_id uuid NOT NULL,
    stop_place_id_version text,
    stop_place_name_de text NOT NULL,
    stop_place_name_it text NOT NULL,
    stop_place_name_en text NOT NULL,
    municipality text NOT NULL,
    stop_point_id uuid NOT NULL,
    stop_point_ref text NOT NULL,
    stop_point_number text NOT NULL,
    stop_point_name_de text NOT NULL,
    stop_point_name_it text NOT NULL,
    transport_type text NOT NULL,
    latitude double precision NOT NULL,
    longitude double precision NOT NULL,
    category_slugs text[] NOT NULL,
    category_labels_de text[] NOT NULL,
    category_labels_it text[] NOT NULL,
    category_labels_en text[] NOT NULL,
    severity text,
    language text NOT NULL,
    CONSTRAINT feedback_test_results_category_slugs_check CHECK ((cardinality(category_slugs) > 0)),
    CONSTRAINT feedback_test_results_check CHECK (((cardinality(category_slugs) = cardinality(category_labels_de)) AND (cardinality(category_slugs) = cardinality(category_labels_it)) AND (cardinality(category_slugs) = cardinality(category_labels_en)))),
    CONSTRAINT feedback_test_results_language_check CHECK ((language = ANY (ARRAY['de'::text, 'it'::text, 'en'::text]))),
    CONSTRAINT feedback_test_results_latitude_check CHECK (((latitude >= ('-90'::integer)::double precision) AND (latitude <= (90)::double precision))),
    CONSTRAINT feedback_test_results_longitude_check CHECK (((longitude >= ('-180'::integer)::double precision) AND (longitude <= (180)::double precision))),
    CONSTRAINT feedback_test_results_severity_check CHECK ((severity = ANY (ARRAY['low'::text, 'medium'::text, 'high'::text]))),
    CONSTRAINT feedback_test_results_test_phase_check CHECK ((test_phase = 'official_testing'::text)),
    CONSTRAINT feedback_test_results_transport_type_check CHECK ((transport_type = ANY (ARRAY['bus'::text, 'train'::text, 'cable_car'::text])))
);

CREATE TABLE public.feedback_upload_capabilities (
    feedback_id uuid NOT NULL,
    storage_path text NOT NULL,
    expires_at timestamp with time zone DEFAULT (now() + '00:15:00'::interval) NOT NULL
);

CREATE TABLE public.portal_staff (
    user_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    is_active boolean DEFAULT true NOT NULL,
    can_manage_stops boolean DEFAULT true NOT NULL,
    can_manage_database boolean DEFAULT true NOT NULL,
    can_view_feedback boolean DEFAULT true NOT NULL,
    can_manage_feedback boolean DEFAULT false NOT NULL,
    can_reply_feedback boolean DEFAULT false NOT NULL,
    CONSTRAINT reply_requires_feedback CHECK (((NOT can_reply_feedback) OR can_view_feedback))
);

CREATE TABLE public.portal_user_management_events (
    id bigint NOT NULL,
    actor_id uuid NOT NULL,
    target_id uuid NOT NULL,
    event text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT portal_user_management_events_event_check CHECK ((event = ANY (ARRAY['access_updated'::text, 'account_create_requested'::text, 'account_created'::text, 'account_create_failed'::text, 'credentials_update_requested'::text, 'credentials_updated'::text, 'credentials_update_failed'::text])))
);

ALTER TABLE public.portal_user_management_events ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.portal_user_management_events_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE public.stop_feedback (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    bus_stop_id uuid NOT NULL,
    overall_rating smallint,
    comment text,
    language text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    cleanliness_rating smallint,
    safety_rating smallint,
    accessibility_rating smallint,
    information_rating smallint,
    shelter_rating smallint,
    has_shelter boolean,
    has_seating boolean,
    has_lighting boolean,
    email text,
    consent_to_contact boolean DEFAULT false NOT NULL,
    severity text,
    description text,
    status text DEFAULT 'new'::text NOT NULL,
    reviewed_at timestamp with time zone,
    reviewed_by uuid,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    stop_point_id uuid,
    CONSTRAINT stop_feedback_accessibility_rating_check CHECK (((accessibility_rating >= 1) AND (accessibility_rating <= 5))),
    CONSTRAINT stop_feedback_category_report_check CHECK ((((severity IS NULL) AND (description IS NULL)) OR (overall_rating IS NULL))),
    CONSTRAINT stop_feedback_cleanliness_rating_check CHECK (((cleanliness_rating >= 1) AND (cleanliness_rating <= 5))),
    CONSTRAINT stop_feedback_comment_check CHECK ((char_length(comment) <= 2000)),
    CONSTRAINT stop_feedback_description_check CHECK (((description IS NULL) OR (char_length(description) <= 500))),
    CONSTRAINT stop_feedback_email_check CHECK (((email IS NULL) OR (char_length(email) <= 320))),
    CONSTRAINT stop_feedback_information_rating_check CHECK (((information_rating >= 1) AND (information_rating <= 5))),
    CONSTRAINT stop_feedback_language_check CHECK ((language = ANY (ARRAY['de'::text, 'it'::text, 'en'::text]))),
    CONSTRAINT stop_feedback_rating_check CHECK (((overall_rating >= 1) AND (overall_rating <= 5))),
    CONSTRAINT stop_feedback_safety_rating_check CHECK (((safety_rating >= 1) AND (safety_rating <= 5))),
    CONSTRAINT stop_feedback_severity_check CHECK (((severity IS NULL) OR (severity = ANY (ARRAY['low'::text, 'medium'::text, 'high'::text])))),
    CONSTRAINT stop_feedback_shelter_rating_check CHECK (((shelter_rating >= 1) AND (shelter_rating <= 5))),
    CONSTRAINT stop_feedback_status_check CHECK ((status = ANY (ARRAY['new'::text, 'in_review'::text, 'resolved'::text, 'dismissed'::text])))
);

CREATE TABLE public.stop_feedback_categories (
    feedback_id uuid NOT NULL,
    category_slug text NOT NULL
);

CREATE TABLE public.stop_feedback_photos (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    feedback_id uuid NOT NULL,
    storage_path text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE TABLE public.stop_points (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    stop_place_id uuid NOT NULL,
    point_ref text NOT NULL,
    id_version text NOT NULL,
    point_number text NOT NULL,
    latitude double precision NOT NULL,
    longitude double precision NOT NULL,
    name_de text NOT NULL,
    name_it text NOT NULL,
    created_by uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    transport_type text DEFAULT 'bus'::text NOT NULL,
    CONSTRAINT stop_points_check CHECK ((point_ref = split_part(TRIM(BOTH '()'::text FROM id_version), ','::text, 1))),
    CONSTRAINT stop_points_id_version_check CHECK ((public.stop_point_parent_ref(id_version) IS NOT NULL)),
    CONSTRAINT stop_points_latitude_check CHECK (((latitude >= ('-90'::integer)::double precision) AND (latitude <= (90)::double precision))),
    CONSTRAINT stop_points_longitude_check CHECK (((longitude >= ('-180'::integer)::double precision) AND (longitude <= (180)::double precision))),
    CONSTRAINT stop_points_name_de_check CHECK ((char_length(TRIM(BOTH FROM name_de)) > 0)),
    CONSTRAINT stop_points_name_it_check CHECK ((char_length(TRIM(BOTH FROM name_it)) > 0)),
    CONSTRAINT stop_points_point_number_check CHECK ((char_length(TRIM(BOTH FROM point_number)) > 0)),
    CONSTRAINT stop_points_transport_type_check CHECK ((transport_type = ANY (ARRAY['bus'::text, 'train'::text, 'cable_car'::text])))
);

ALTER TABLE ONLY public.bus_stops
    ADD CONSTRAINT bus_stops_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.bus_stops
    ADD CONSTRAINT bus_stops_stop_code_key UNIQUE (stop_code);

ALTER TABLE ONLY public.feedback_categories
    ADD CONSTRAINT feedback_categories_pkey PRIMARY KEY (slug);

ALTER TABLE ONLY public.feedback_categories
    ADD CONSTRAINT feedback_categories_sort_order_key UNIQUE (sort_order) DEFERRABLE;

ALTER TABLE ONLY public.feedback_configuration_events
    ADD CONSTRAINT feedback_configuration_events_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.feedback_form_settings
    ADD CONSTRAINT feedback_form_settings_pkey PRIMARY KEY (singleton);

ALTER TABLE ONLY public.feedback_replies
    ADD CONSTRAINT feedback_replies_feedback_id_key UNIQUE (feedback_id);

ALTER TABLE ONLY public.feedback_replies
    ADD CONSTRAINT feedback_replies_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.feedback_test_results
    ADD CONSTRAINT feedback_test_results_pkey PRIMARY KEY (feedback_id);

ALTER TABLE ONLY public.feedback_upload_capabilities
    ADD CONSTRAINT feedback_upload_capabilities_pkey PRIMARY KEY (feedback_id);

ALTER TABLE ONLY public.feedback_upload_capabilities
    ADD CONSTRAINT feedback_upload_capabilities_storage_path_key UNIQUE (storage_path);

ALTER TABLE ONLY public.portal_staff
    ADD CONSTRAINT portal_staff_pkey PRIMARY KEY (user_id);

ALTER TABLE ONLY public.portal_user_management_events
    ADD CONSTRAINT portal_user_management_events_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.stop_feedback_categories
    ADD CONSTRAINT stop_feedback_categories_pkey PRIMARY KEY (feedback_id, category_slug);

ALTER TABLE public.stop_feedback
    ADD CONSTRAINT stop_feedback_contact_consistency_check CHECK (((consent_to_contact AND (email IS NOT NULL) AND (char_length(TRIM(BOTH FROM email)) > 3)) OR ((NOT consent_to_contact) AND (email IS NULL)))) NOT VALID;

ALTER TABLE ONLY public.stop_feedback_photos
    ADD CONSTRAINT stop_feedback_photos_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.stop_feedback_photos
    ADD CONSTRAINT stop_feedback_photos_storage_path_key UNIQUE (storage_path);

ALTER TABLE ONLY public.stop_feedback
    ADD CONSTRAINT stop_feedback_pkey PRIMARY KEY (id);

ALTER TABLE public.stop_feedback
    ADD CONSTRAINT stop_feedback_review_consistency_check CHECK ((((status = 'new'::text) AND (reviewed_at IS NULL) AND (reviewed_by IS NULL)) OR ((status <> 'new'::text) AND (reviewed_at IS NOT NULL) AND (reviewed_by IS NOT NULL)))) NOT VALID;

ALTER TABLE ONLY public.stop_points
    ADD CONSTRAINT stop_points_id_place_unique UNIQUE (id, stop_place_id);

ALTER TABLE ONLY public.stop_points
    ADD CONSTRAINT stop_points_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.stop_points
    ADD CONSTRAINT stop_points_point_ref_key UNIQUE (point_ref);

CREATE INDEX bus_stops_active_idx ON public.bus_stops USING btree (created_at DESC) WHERE (archived_at IS NULL);

CREATE INDEX bus_stops_location_idx ON public.bus_stops USING btree (latitude, longitude);

CREATE INDEX bus_stops_missing_municipalities_idx ON public.bus_stops USING btree (id) WHERE municipality_names_missing;

CREATE INDEX bus_stops_published_idx ON public.bus_stops USING btree (is_published) WHERE is_published;

CREATE INDEX bus_stops_source_ref_idx ON public.bus_stops USING btree (split_part(TRIM(BOTH '()'::text FROM id_version), ','::text, 1)) WHERE (id_version IS NOT NULL);

CREATE INDEX bus_stops_stop_id_idx ON public.bus_stops USING btree (stop_id);

CREATE INDEX feedback_replies_feedback_idx ON public.feedback_replies USING btree (feedback_id);

CREATE INDEX feedback_test_results_point_submitted_idx ON public.feedback_test_results USING btree (stop_point_id, submitted_at DESC);

CREATE INDEX feedback_test_results_submitted_idx ON public.feedback_test_results USING btree (submitted_at DESC);

CREATE INDEX feedback_upload_capabilities_expiry_idx ON public.feedback_upload_capabilities USING btree (expires_at);

CREATE INDEX stop_feedback_categories_category_idx ON public.stop_feedback_categories USING btree (category_slug);

CREATE INDEX stop_feedback_inbox_idx ON public.stop_feedback USING btree (status, created_at DESC);

CREATE INDEX stop_feedback_photos_feedback_idx ON public.stop_feedback_photos USING btree (feedback_id);

CREATE INDEX stop_feedback_point_created_idx ON public.stop_feedback USING btree (stop_point_id, created_at DESC);

CREATE INDEX stop_feedback_point_recent_idx ON public.stop_feedback USING btree (stop_point_id, created_at DESC, id DESC);

CREATE INDEX stop_feedback_severity_idx ON public.stop_feedback USING btree (severity, created_at DESC);

CREATE INDEX stop_feedback_stop_created_idx ON public.stop_feedback USING btree (bus_stop_id, created_at DESC);

CREATE INDEX stop_feedback_stop_idx ON public.stop_feedback USING btree (bus_stop_id, created_at DESC);

CREATE INDEX stop_points_place_idx ON public.stop_points USING btree (stop_place_id);

CREATE CONSTRAINT TRIGGER capture_structured_test_feedback AFTER INSERT ON public.stop_feedback DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.capture_structured_test_feedback();

CREATE TRIGGER require_feedback_stop_point BEFORE INSERT ON public.stop_feedback FOR EACH ROW EXECUTE FUNCTION public.require_feedback_stop_point();

ALTER TABLE ONLY public.bus_stops
    ADD CONSTRAINT bus_stops_created_by_fkey FOREIGN KEY (created_by) REFERENCES auth.users(id);

ALTER TABLE ONLY public.feedback_replies
    ADD CONSTRAINT feedback_replies_author_id_fkey FOREIGN KEY (author_id) REFERENCES auth.users(id) ON DELETE RESTRICT;

ALTER TABLE ONLY public.feedback_replies
    ADD CONSTRAINT feedback_replies_feedback_id_fkey FOREIGN KEY (feedback_id) REFERENCES public.stop_feedback(id) ON DELETE CASCADE;

ALTER TABLE ONLY public.feedback_upload_capabilities
    ADD CONSTRAINT feedback_upload_capabilities_feedback_id_fkey FOREIGN KEY (feedback_id) REFERENCES public.stop_feedback(id) ON DELETE CASCADE;

ALTER TABLE ONLY public.portal_staff
    ADD CONSTRAINT portal_staff_user_id_fkey FOREIGN KEY (user_id) REFERENCES auth.users(id) ON DELETE CASCADE;

ALTER TABLE ONLY public.stop_feedback
    ADD CONSTRAINT stop_feedback_bus_stop_id_fkey FOREIGN KEY (bus_stop_id) REFERENCES public.bus_stops(id) ON DELETE RESTRICT;

ALTER TABLE ONLY public.stop_feedback_categories
    ADD CONSTRAINT stop_feedback_categories_category_slug_fkey FOREIGN KEY (category_slug) REFERENCES public.feedback_categories(slug);

ALTER TABLE ONLY public.stop_feedback_categories
    ADD CONSTRAINT stop_feedback_categories_feedback_id_fkey FOREIGN KEY (feedback_id) REFERENCES public.stop_feedback(id) ON DELETE CASCADE;

ALTER TABLE ONLY public.stop_feedback_photos
    ADD CONSTRAINT stop_feedback_photos_feedback_id_fkey FOREIGN KEY (feedback_id) REFERENCES public.stop_feedback(id) ON DELETE CASCADE;

ALTER TABLE ONLY public.stop_feedback
    ADD CONSTRAINT stop_feedback_point_place_fkey FOREIGN KEY (stop_point_id, bus_stop_id) REFERENCES public.stop_points(id, stop_place_id) ON DELETE RESTRICT;

ALTER TABLE ONLY public.stop_feedback
    ADD CONSTRAINT stop_feedback_reviewed_by_fkey FOREIGN KEY (reviewed_by) REFERENCES auth.users(id) ON DELETE SET NULL;

ALTER TABLE ONLY public.stop_points
    ADD CONSTRAINT stop_points_created_by_fkey FOREIGN KEY (created_by) REFERENCES auth.users(id);

ALTER TABLE ONLY public.stop_points
    ADD CONSTRAINT stop_points_stop_place_id_fkey FOREIGN KEY (stop_place_id) REFERENCES public.bus_stops(id) ON DELETE CASCADE;

-- Default form configuration (as seeded by the Supabase migrations).
INSERT INTO public.feedback_categories VALUES ('weather_protection', 1, 'Witterungsschutz fehlt', 'Manca la protezione dalle intemperie', 'Weather protection is missing', true, NULL);
INSERT INTO public.feedback_categories VALUES ('seating', 2, 'Sitzplatz fehlt', 'Mancano posti a sedere', 'Seating is missing', true, NULL);
INSERT INTO public.feedback_categories VALUES ('safe_sidewalk', 3, 'Sicherer Gehweg zur Haltestelle fehlt', 'Manca un percorso pedonale sicuro verso la fermata', 'Safe footpath to the stop is missing', true, NULL);
INSERT INTO public.feedback_categories VALUES ('safe_crossing', 4, 'Keine sichere Querung der Straße zur Haltestelle', 'Manca un attraversamento sicuro verso la fermata', 'Safe road crossing to the stop is missing', true, NULL);
INSERT INTO public.feedback_categories VALUES ('passenger_information', 5, 'Fahrgastinformation fehlt oder ist mangelhaft', 'Le informazioni ai passeggeri mancano o sono insufficienti', 'Passenger information is missing or inadequate', true, NULL);
INSERT INTO public.feedback_categories VALUES ('lighting', 6, 'Beleuchtung fehlt', 'Manca l’illuminazione', 'Lighting is missing', true, NULL);
INSERT INTO public.feedback_categories VALUES ('accessibility', 7, 'Barrierefreiheit nicht gegeben', 'La fermata non è accessibile', 'Accessibility is inadequate', true, NULL);
INSERT INTO public.feedback_categories VALUES ('shading', 8, 'Beschattung fehlt', 'Manca l’ombreggiatura', 'Shade is missing', true, NULL);
INSERT INTO public.feedback_categories VALUES ('bicycle_parking', 9, 'Fahrradabstellplatz fehlt', 'Manca il parcheggio per biciclette', 'Bicycle parking is missing', true, NULL);
INSERT INTO public.feedback_categories VALUES ('waste_bin', 10, 'Abfallbehälter fehlt', 'Manca il cestino dei rifiuti', 'Waste bin is missing', true, NULL);
INSERT INTO public.feedback_form_settings VALUES (true, true, 10485760, now(), NULL);
