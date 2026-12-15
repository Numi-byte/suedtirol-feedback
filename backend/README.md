# Feedback backend (Java, AWS)

Spring Boot 3 / Java 21 service that replaces everything the apps get from
Supabase today:

| Supabase feature | Replacement in this backend |
| --- | --- |
| Postgres database, migrations | PostgreSQL (Amazon RDS / Aurora), Flyway migrations in `src/main/resources/db/migration` |
| SQL functions (RPC) with their permission checks | The same SQL functions, unchanged, called by REST endpoints |
| Row level security on table reads/writes | Section checks in the endpoints (`portal_has_access`, `is_portal_owner`) |
| Supabase Auth (e-mail + password) | Microsoft Entra ID via MSAL, server-side sessions |
| Auth admin (create user, change e-mail/password) | Owner endpoints under `/api/portal/users` |
| Storage bucket `feedback-photos` + signed URLs | Private Amazon S3 bucket + presigned URLs |

`V1__baseline_from_supabase.sql` is generated from the schema the Supabase
migrations produce (up to `20261130120000`), so tables, constraints, triggers
and function bodies are identical. The only changes are documented at the top
of that file (Auth → `auth.users` with the same UUIDs, Storage → S3, owner by
e-mail).

## Owner

The account with every right (it also manages users) is configured with
`PORTAL_OWNER_EMAIL`. The default is **`Numair.Ahmed@sta.bz.it`**. That person
signs in with Microsoft and gets every section immediately. The previous
Supabase owner (`numairahmed11@gmail.com`) has no special rights any more. The
owner is not stored as a hard-coded user id: changing the variable and
restarting moves ownership.

## Authentication (MSAL)

This follows the lost-and-found project (`lf-frontend` / `lf-backend`):

1. The portal runs the Microsoft authorization-code flow with PKCE (as in
   `lf-frontend/src/auth/msalAuth.ts`, scope `openid profile email`).
2. It posts the ID token to `POST /api/auth/msal/exchange` with body `{"idToken": "..."}`.
3. The backend checks the signature against Microsoft's keys, the issuer, the expiry,
   the audience (`MSAL_CLIENT_ID`) and the tenant (`MSAL_TENANT_IDS`).
4. It finds the account by e-mail (case-insensitive) or creates it. On first
   sign-in it links the Microsoft object id, and after that the object id must match.
5. Accounts without any section are refused with `403`, as Supabase login was.
   They still appear in the owner's user list, so the owner can grant access.
6. The response sets an httpOnly cookie `FB_SESSION` and also returns
   `sessionToken`. A Next.js server can store that token in its own cookie and
   send `Authorization: Bearer <sessionToken>` to the backend.

Rights are evaluated on every request, so deactivating a user takes effect
immediately. When cookie-authenticated requests change data, they must come
from an origin in `CORS_ALLOWED_ORIGINS`.

### Entra ID app registration

- Platform: *Single-page application*. Redirect URI: the portal's login callback,
  for example `https://<portal-domain>/login`.
- Supported account types: *this organizational directory only* (the STA tenant).
- Configure `MSAL_CLIENT_ID` (Application ID) and `MSAL_TENANT_IDS` (Directory ID)
  on the backend, and the same values in the portal.

## API

All responses are JSON, using the same snake_case field names the apps
received from Supabase. Errors are `{"error": "...", "code": "<sqlstate>"}`
and keep the same messages. HTTP status codes: 400 validation, 401 not signed
in, 403 no access (`42501`), 409 concurrent change (`40001`) or duplicate.

### Public (no sign-in) — `client/`

| Endpoint | Previously |
| --- | --- |
| `GET /api/public/stops` | `rpc list_published_stop_search` |
| `GET /api/public/stops/{placeId}/points` | `rpc list_published_stop_points` |
| `GET /api/public/stop-points/{pointId}` | `rpc get_published_stop_point` (404 if not published) |
| `GET /api/public/stop-points/{pointId}/threads` | `rpc list_public_stop_point_threads` |
| `GET /api/public/feedback-form-config` | `rpc get_feedback_form_config` |
| `POST /api/public/feedback` | `rpc create_stop_point_feedback` |
| `POST /api/public/feedback/{id}/photo?token=…` | Storage upload + `rpc register_feedback_photo` |

`POST /api/public/feedback` takes this body:
`{"stopPointId", "categories": [...], "severity": null, "description", "email", "consentToContact", "language", "uploadToken", "photoExtension"}`
It returns `{"id"}`. To attach a photo, send a fresh random `uploadToken` (UUID)
and `photoExtension` (`jpg`/`png`/`webp`). Then, within 15 minutes, upload the
image as multipart field `file`, or as the raw request body with its
`Content-Type`. Only one photo is accepted per report. Size, type and the
file's real format are checked against the current settings.

### Portal (signed in) — `protected/`

| Endpoint | Section | Previously |
| --- | --- | --- |
| `GET /api/auth/session` · `POST /api/auth/logout` | – | `auth.getUser` · `auth.signOut` |
| `GET /api/portal/access` | – | `rpc get_portal_access`, `can_reply_to_feedback`, `is_portal_staff` |
| `GET /api/portal/feedback?page&pageSize&replies=all\|replied\|unreplied` | feedback | `stop_feedback` select + counts + signed photo URLs |
| `PUT /api/portal/feedback/{id}/reply` `{"body"}` | feedback + reply | `rpc reply_to_feedback` |
| `PUT /api/portal/feedback/{id}/status` `{"status"}` | feedback | `rpc update_feedback_status` |
| `GET /api/portal/feedback/photos/{photoId}` | feedback | `storage.createSignedUrl` |
| `GET /api/portal/stops?scope=active\|archived&q&missing&page&pageSize` | database | `bus_stops` select with search |
| `GET /api/portal/stops/{id}` | database | stop + its `stop_points` |
| `POST /api/portal/stops` · `PUT /api/portal/stops/{id}` | database | `bus_stops` insert / update |
| `POST /api/portal/stops/{id}/archive` · `/restore` | database | `bus_stops` update |
| `PUT /api/portal/stop-points/{id}/transport-type` | database | `stop_points` update |
| `POST /api/portal/imports/stop-places` `{"rows","published"}` | stops | `rpc import_stop_place_batch` |
| `POST /api/portal/imports/stop-points` `{"rows"}` | stops | `rpc import_stop_point_batch` |
| `POST /api/portal/imports/efa-stop-places` `{"rows"}` | stops | `rpc import_efa_stop_place_batch` |
| `GET /api/portal/municipalities/missing?after&limit` | database | `rpc list_stops_missing_municipality` |
| `POST /api/portal/municipalities/fill` `{"rows"}` | database | `rpc fill_missing_stop_municipalities` |
| `GET /api/portal/exports/{places\|points\|feedback}?scope&q&missing&place&replies` | database / feedback | `/exports` route (same CSV) |
| `GET /api/portal/feedback-settings` | feedbackSettings | `rpc get_feedback_form_config` |
| `PUT /api/portal/feedback-settings/photos` `{"photosEnabled","maxPhotoBytes"}` | feedbackSettings | `rpc set_feedback_photo_settings` |
| `PUT /api/portal/feedback-settings/categories/{slug}` | feedbackSettings | `rpc save_feedback_category` |
| `PUT /api/portal/feedback-settings/category-order` `{"slugs","expected"}` | feedbackSettings | `rpc reorder_feedback_categories` |
| `GET /api/portal/users?page&search` | owner | `rpc list_portal_users` |
| `POST /api/portal/users` `{"email", "active", "stops", "database", "feedback", "feedbackSettings", "replyFeedback"}` | owner | `auth.admin.createUser` + `set_portal_user_access` |
| `PUT /api/portal/users/{id}/access` | owner | `rpc set_portal_user_access` |
| `PUT /api/portal/users/{id}/email` `{"email"}` | owner | `auth.admin.updateUserById` |

There are no passwords any more: the owner registers a person's Microsoft
e-mail, and the person signs in with Microsoft. The import, EFA and
municipality endpoints take the same row objects the portal already sends to
the SQL functions.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/feedback` | JDBC URL (on RDS add `?sslmode=require`) |
| `DATABASE_USER` / `DATABASE_PASSWORD` | `feedback` | Database credentials (use Secrets Manager on AWS) |
| `PORTAL_OWNER_EMAIL` | `Numair.Ahmed@sta.bz.it` | Account with every right |
| `MSAL_CLIENT_ID` | – | Entra app (client) id; tokens must be issued for it |
| `MSAL_TENANT_IDS` | – | Allowed tenant id(s), comma separated |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:3000,http://localhost:3001` | Public site and portal origins |
| `S3_BUCKET` | `feedback-photos` | Private photo bucket |
| `AWS_REGION` | `eu-central-1` | Region of the bucket |
| `S3_KEY_PREFIX` | – | Optional key prefix inside the bucket |
| `S3_ENDPOINT`, `S3_PUBLIC_ENDPOINT`, `S3_PATH_STYLE` | – | Only for MinIO/LocalStack in development |
| `SESSION_TTL` | `PT8H` | Session lifetime |
| `SESSION_COOKIE_SECURE` / `SESSION_COOKIE_SAME_SITE` / `SESSION_COOKIE_DOMAIN` | prod: `true` / `None` / – | Session cookie |
| `FEEDBACK_RATE_LIMIT` | `30` | Anonymous submissions per client IP per 10 minutes (per instance) |
| `DATABASE_POOL_SIZE` | `10` | Connection pool size |

The `prod` profile (set in the Docker image) turns on secure cookies.

## Running locally

With Docker:

```bash
cd backend && docker compose up --build
```

This starts PostgreSQL, MinIO (photo bucket `feedback-photos`) and the backend
on `http://localhost:8080`. Health check: `GET /actuator/health`.

Without Docker, start a PostgreSQL database and run:

```bash
cd backend && mvn spring-boot:run
```

Tests:

```bash
cd backend && mvn verify
```

To also run the database-backed sign-in tests, point `TEST_DATABASE_URL`,
`TEST_DATABASE_USER` and `TEST_DATABASE_PASSWORD` at an empty, disposable database.

## Deploying on AWS

The recommended setup is ECS Fargate behind an Application Load Balancer.

1. **Database**: Amazon RDS for PostgreSQL 16 or 17, in private subnets. Create
   a database `feedback`, and store the user and password in Secrets Manager
   (`feedback/db`). The backend creates the schema with Flyway on first start.
2. **Photos**: a private S3 bucket with all public access blocked, versioning
   and default encryption. The backend only uses presigned URLs.
3. **Container image**: an ECR repository `feedback-backend`.
4. **Service**: an ECS Fargate service based on
   `deploy/ecs-task-definition.json` (replace the `<…>` placeholders). The task
   role needs `deploy/task-role-policy.json`. The execution role needs to read
   the database secret. Put the service behind an HTTPS ALB with health check
   path `/actuator/health`, and allow the task's security group to reach RDS
   on port 5432.
5. **Deploy pipeline**: `.github/workflows/backend-deploy.yml` builds the image,
   pushes it to ECR and updates the ECS service on every push to `main` that
   touches `backend/`. To turn it on:
   - add the secret `AWS_DEPLOY_ROLE_ARN` (an IAM role trusted for GitHub OIDC
     with ECR push and ECS deploy rights)
   - add the variable `ECS_CLUSTER`, plus optionally `AWS_REGION`,
     `ECR_REPOSITORY`, `ECS_SERVICE` and `ECS_TASK_FAMILY`
   - set the variable `AWS_DEPLOY_ENABLED=true`

   `.github/workflows/backend-ci.yml` runs the tests and the Docker build on
   every change.

The image also runs unchanged on App Runner, Elastic Beanstalk (Docker) or EKS.
Only the environment variables above are needed.

## Migrating from Supabase

1. Deploy the backend against the empty RDS database once, so Flyway creates the schema.
2. Stop changes in the old portal, then copy the data. Run this from a machine
   that can reach both databases:

   ```bash
   SOURCE_DATABASE_URL='postgresql://…supabase…/postgres' \
   TARGET_DATABASE_URL='postgresql://…rds…/feedback' \
   backend/scripts/migrate-from-supabase.sh
   ```

   It copies all tables and the account ids/e-mails. Existing permissions keep
   working as soon as each person signs in with a Microsoft account that has
   the same e-mail address. At the end it compares row counts.
3. Copy the photos. Supabase Storage is S3-compatible: create S3 access keys
   under *Project Settings → Storage*, then run:

   ```bash
   aws s3 sync s3://feedback-photos ./photos --endpoint-url https://<project-ref>.supabase.co/storage/v1/s3 --region <supabase-region>
   ```

   ```bash
   aws s3 sync ./photos s3://<PHOTO_BUCKET>/
   ```

   Object names (`<report id>/<token>.<ext>`) stay the same, so the stored photo
   paths keep working.
4. Point the apps at the backend (see the API table above).
