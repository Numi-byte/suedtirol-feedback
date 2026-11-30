-- Server-side sessions created after a successful Microsoft (MSAL) sign-in.
-- Only a SHA-256 hash of the random session token is stored.
create table public.app_sessions (
  token_hash text primary key,
  user_id uuid not null references auth.users(id) on delete cascade,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  user_agent text
);
create index app_sessions_expires_idx on public.app_sessions (expires_at);
create index app_sessions_user_idx on public.app_sessions (user_id);

-- Owner-managed accounts are Microsoft identities identified by e-mail; the
-- owner pre-registers them, so the audit log records registrations and
-- e-mail changes instead of password changes.
alter table public.portal_user_management_events drop constraint portal_user_management_events_event_check;
alter table public.portal_user_management_events add constraint portal_user_management_events_event_check
  check (event in ('access_updated', 'account_create_requested', 'account_created', 'account_create_failed',
    'credentials_update_requested', 'credentials_updated', 'credentials_update_failed', 'email_updated'));
