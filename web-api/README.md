# NOVA PING API — Cloudflare Worker + D1

## Status

Backend implementation and test suite are committed on the prototype branch.
No Cloudflare Worker or D1 resource has been created or deployed. Production
activation still requires a Supabase project, a dedicated D1 database and an
approved deployment.

## Architecture

- Cloudflare Worker: HTTPS API boundary.
- Cloudflare D1: session storage, isolated by verified Supabase user ID.
- Supabase Auth: end-user identity for web and Android.
- Web dashboard: authenticates users and reads only their own sessions.
- Android: explicit user-triggered sync only; local history remains authoritative.

Existing Cloudflare Workers for other projects are not reused.

## Identity provider

The Worker validates Supabase Auth access tokens using asymmetric JWT signing
keys (ES256 or RS256).

Required Worker variable:
- `SUPABASE_URL`: project URL, e.g. `https://<project-ref>.supabase.co`.

In the Supabase project:
1. Enable email authentication and configure email confirmation.
2. Use an asymmetric signing key (ES256 recommended).
3. Keep access-token lifetime short and enable refresh-token rotation.
4. Do not use the legacy HS256 shared JWT secret for this Worker.
5. Never place a Supabase secret/service-role key in the browser or Android app.

The Worker validates signature, issuer, audience, expiry, algorithm and authenticated
role against the project's public JWKS endpoint. The stable `sub` claim becomes
the account owner ID. Signing-key revocation is observed after JWKS cache refresh.

## Routes

- `GET /health`: public service health.
- `POST /v1/sessions`: authenticated, idempotent session import.
- `GET /v1/sessions?limit=10&cursor=...`: authenticated account-scoped listing.
- `DELETE /v1/sessions/{sessionId}`: authenticated account-scoped deletion.

All private routes require `Authorization: Bearer <Supabase access token>`.
CORS is allow-list based through `ALLOWED_ORIGINS`.

## Data safeguards

- D1 queries use prepared statements.
- Every read/write/delete is scoped by the verified identity's `userId`.
- Atomic `INSERT OR IGNORE` handles concurrent duplicate submissions.
- Same ID + same content is idempotent; different content is a 409 conflict.
- Request bodies are streamed and limited to 32 KiB.
- Per-user API traffic is limited to 60 requests per minute in D1.
- CORS uses an explicit origin allow-list.
- Strict schema and measurement interpretation checks.
- No packet contents, match-server IPs or game account IDs are stored.
- HTTPS checkpoint timing is never labelled as in-match game ping.

## Local development

1. Install Node.js 20+.
2. In `web-api/`, run `npm install`.
3. Copy `.dev.vars.example` to `.dev.vars` and fill the Supabase project URL.
4. The D1 ID in Wrangler config is a local-only placeholder. Replace it with the
   ID of a dedicated NOVA PING D1 database before remote migration or deployment.
5. Run `npm test`.
6. Run `npm run db:migrate:local`.
7. Run `npm run dev`.

## Production setup — not yet performed

1. Create a dedicated D1 database named `nova-ping-db` in the approved Cloudflare account.
2. Replace the placeholder `database_id` in `wrangler.jsonc`.
3. Set `SUPABASE_URL` and exact production `ALLOWED_ORIGINS`.
4. Run `npm run db:migrate:remote` only after reviewing the target database.
5. Deploy with `npm run deploy` after tests and a dry run pass.
6. Configure the web app with the public Supabase project URL, publishable key and API URL.
7. Add Android login and explicit sync after verifying the current app's storage model.

No remote database migration or deployment is performed by this branch.
