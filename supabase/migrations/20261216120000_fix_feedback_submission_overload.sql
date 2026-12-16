-- Repairs public feedback submission on databases that also carry the
-- environment/campaign migrations (20261118140000 … 20261118163000).
--
-- Those migrations renamed the 9-argument create_stop_point_feedback to
-- feedback_submit_legacy and published a 13-argument wrapper under the public
-- name. 20261130120000 then used "create or replace" with the 9-argument
-- signature, which on such a database did not replace anything: it added a
-- second public function. PostgREST cannot choose between the two overloads
-- (PGRST203), so every submission from the website was rejected.
--
-- This migration moves the optional-severity body to where the wrapper expects
-- it and leaves exactly one public create_stop_point_feedback. On a database
-- without the wrapper it changes nothing. It is safe to run more than once.
begin;

do $$
declare
  nine constant text := 'uuid,text[],text,text,text,boolean,text,uuid,text';
  wrapper constant text := nine || ',uuid,uuid,uuid,uuid';
begin
  if to_regprocedure('public.create_stop_point_feedback(' || wrapper || ')') is null then
    return;
  end if;
  if to_regprocedure('public.create_stop_point_feedback(' || nine || ')') is not null then
    execute 'drop function if exists public.feedback_submit_legacy(' || nine || ')';
    execute 'alter function public.create_stop_point_feedback(' || nine || ') rename to feedback_submit_legacy';
  end if;
  if to_regprocedure('public.feedback_submit_legacy(' || nine || ')') is null then
    raise exception 'feedback_submit_legacy is missing; feedback submission cannot be repaired automatically';
  end if;
  -- Only the wrapper is callable from outside, exactly as before.
  execute 'revoke all on function public.feedback_submit_legacy(' || nine || ') from public, anon, authenticated';
end;
$$;

notify pgrst, 'reload schema';
commit;
