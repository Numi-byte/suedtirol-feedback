#!/usr/bin/env bash
# Copies all data from the Supabase project into the AWS database.
#
#   SOURCE_DATABASE_URL  Supabase connection string (Project Settings → Database,
#                        "Session pooler" or direct), e.g. postgresql://postgres.xxxx:...@...:5432/postgres
#   TARGET_DATABASE_URL  The RDS database, e.g. postgresql://feedback:...@xxx.rds.amazonaws.com:5432/feedback
#
# Run it once, after the backend has started against the empty target database
# (so Flyway has created the schema) and while nobody uses the old portal.
# Requires psql/pg_dump 15+ on the machine running it. Photos are copied
# separately (see backend/README.md, "Migrating from Supabase").
set -euo pipefail
: "${SOURCE_DATABASE_URL:?set SOURCE_DATABASE_URL}"
: "${TARGET_DATABASE_URL:?set TARGET_DATABASE_URL}"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

tables=(bus_stops stop_points feedback_categories feedback_form_settings stop_feedback stop_feedback_categories
  stop_feedback_photos feedback_replies feedback_upload_capabilities feedback_test_results portal_staff
  portal_user_management_events feedback_configuration_events)

existing=$(psql "$TARGET_DATABASE_URL" -Atc "select count(*) from public.stop_feedback")
if [[ "$existing" != "0" && "${FORCE:-}" != "1" ]]; then
  echo "The target already contains $existing reports. Refusing to overwrite (set FORCE=1 to replace all data)." >&2
  exit 1
fi

echo "Exporting Supabase accounts (id, e-mail)…"
psql "$SOURCE_DATABASE_URL" -v ON_ERROR_STOP=1 -Atc \
  "\\copy (select id, coalesce(nullif(lower(trim(email)), ''), 'no-email+' || id || '@invalid.local'), created_at from auth.users) to '$work/users.csv' with csv"

echo "Exporting public tables…"
dump_args=(--data-only --no-owner --no-privileges --schema=public)
for t in "${tables[@]}"; do dump_args+=(--table="public.$t"); done
pg_dump "$SOURCE_DATABASE_URL" "${dump_args[@]}" | grep -v -E '^\\(un)?restrict ' > "$work/data.sql"

echo "Importing into the AWS database…"
{
  echo "\\set ON_ERROR_STOP on"
  echo "begin;"
  # Load rows as they are: no triggers (e.g. test-result capture) and no FK
  # checks while tables arrive in arbitrary order. Requires the RDS master user.
  echo "set local session_replication_role = replica;"
  echo "truncate public.app_sessions, auth.users cascade;"
  printf 'truncate %s cascade;\n' "$(printf 'public.%s,' "${tables[@]}" | sed 's/,$//')"
  echo "\\copy auth.users(id, email, created_at) from '$work/users.csv' with csv"
  cat "$work/data.sql"
  echo "commit;"
} > "$work/import.sql"
psql "$TARGET_DATABASE_URL" -v ON_ERROR_STOP=1 -q -f "$work/import.sql" > /dev/null

echo "Verifying…"
for t in "${tables[@]}"; do
  src=$(psql "$SOURCE_DATABASE_URL" -Atc "select count(*) from public.$t")
  dst=$(psql "$TARGET_DATABASE_URL" -Atc "select count(*) from public.$t")
  printf '%-32s supabase=%-8s aws=%s\n' "$t" "$src" "$dst"
  [[ "$src" == "$dst" ]] || { echo "Row count mismatch in $t" >&2; exit 1; }
done
psql "$TARGET_DATABASE_URL" -Atc "select 'Owner: ' || s.owner_email || case when exists (select 1 from auth.users u where lower(u.email) = lower(s.owner_email)) then ' (account exists)' else ' (account is created at first sign-in)' end from public.portal_settings s"
echo "Done. The owner gets every right on first Microsoft sign-in with the configured owner e-mail."
