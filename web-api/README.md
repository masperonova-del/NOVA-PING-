# NOVA PING API — Cloudflare Worker + D1

## Status

Backend implementation and test suite are committed on the prototype branch.
A dedicated Supabase project, Cloudflare D1 database and initial Worker deployment
now exist. The Worker is reachable on workers.dev; production browser access remains
restricted to the local development origin until the final site domain is selected.

## Architecture

- Cloudflare Worker: HTTPS API boundary.
- Cloudflare D1: session storage, isolated by verified Supabase user ID.
- Supabase Auth: end-user identity for web and Android.
- Web dashboard: authenticates users and reads only their own sessions.
- Android: explicit user-triggered sync only; local history remains authoritative.

Existing Cloudflare Workers for other projects are not reused.

## Identity provider

The Worker validates Supabase Auth access tokens with native Web Crypto
against asymmetric JWT signing keys (ES256 or RS256). The Worker bundle has no
runtime dependency on jose; jose remains a development dependency for test-token
generation.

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

## Deployed infrastructure

- Supabase project: `https://vhrmmtriijhaoxixaafp.supabase.co`.
- Cloudflare D1: `nova-ping-db`, EU jurisdiction, primary region EEUR.
- Worker: `https://nova-ping-api.novamaspero28.workers.dev`.
- D1 schema: `sessions` and `api_rate_limits` created successfully through the D1 API.
- Worker bindings: `DB`, `SUPABASE_URL`, and `ALLOWED_ORIGINS`.
- Current CORS allow-list is intentionally limited to `http://localhost:5173`.
- Worker logs and traces are enabled with persistence disabled.
- The Wrangler migration tracker has not yet been reconciled with the schema applied directly through the D1 API; run the idempotent remote migration before the next CLI-managed schema change.
- Supabase Auth must be confirmed to issue ES256 or RS256 tokens before authenticated API calls can be considered production-ready. The Worker deliberately rejects legacy HS256 tokens.
- The static website is not deployed yet.

## Local development

1. Install Node.js 20+.
2. In `web-api/`, run `npm install`.
3. Copy `.dev.vars.example` to `.dev.vars` and fill the Supabase project URL.
4. The D1 ID in Wrangler config is a local-only placeholder. Replace it with the
   ID of a dedicated NOVA PING D1 database before remote migration or deployment.
5. Run `npm test`.
6. Run `npm run db:migrate:local`.
7. Run `npm run dev`.

## Remaining production setup

1. Confirm Supabase Auth is using an asymmetric ES256 or RS256 signing key and that the JWKS endpoint exposes the active public key.
2. Choose the final website domain and add it to Supabase Auth redirect URLs and the Worker `ALLOWED_ORIGINS` allow-list.
3. Reconcile Wrangler's remote migration history with the already-created schema, then keep future changes in versioned migrations.
4. Deploy the static website and test sign-up, confirmation, login, session listing, and account-scoped deletion.
5. Add Android login and explicit sync only after verifying the current app's storage model.

No remote database migration or deployment is performed by this branch.
