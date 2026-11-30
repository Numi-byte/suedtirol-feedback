-- The feedback form no longer asks how strongly the problem affects the visitor.
-- New reports store severity as NULL; everything else is processed unchanged.
-- Existing reports keep their stored severity.
begin;

-- Rating-based legacy rows still need severity and description to be empty;
-- category reports may now omit severity.
alter table public.stop_feedback drop constraint stop_feedback_category_report_check;
alter table public.stop_feedback
  add constraint stop_feedback_category_report_check
  check ((severity is null and description is null) or overall_rating is null);

alter table public.feedback_test_results alter column severity drop not null;

create or replace function public.create_stop_point_feedback(
  p_stop_point_id uuid, p_categories text[], p_severity text,
  p_description text default null, p_email text default null,
  p_consent_to_contact boolean default false, p_language text default 'de',
  p_upload_token uuid default null, p_photo_extension text default null
) returns uuid language plpgsql security definer set search_path = public, pg_temp as $$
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

notify pgrst, 'reload schema';
commit;
