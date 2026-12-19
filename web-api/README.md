# NOVA PING API — Cloudflare Worker scaffold

## Status

Code scaffold only. No Worker or D1 resource has been created or deployed.
The private API intentionally fails closed until a real end-user identity provider
is selected and implemented.

## Planned architecture

- Cloudflare Worker: HTTPS API boundary.
- Cloudflare D1: private session metadata and validated session payloads.
- Browser dashboard: public shell; no private data without a user session.
- Android: explicit user-triggered sync only.

Existing Cloudflare Workers for other projects are not reused.

## Routes

- `GET /health`: public service health.
- `POST /v1/sessions`: authenticated, idempotent session import.
- `GET /v1/sessions?limit=10&cursor=...`: authenticated account-scoped listing.
- `DELETE /v1/sessions/{sessionId}`: authenticated account-scoped deletion.

## Security gate — required before activation

Implement `getAuthenticatedUser()` in `src/index.js` with a selected identity
provider. Validate token signature, issuer, audience, expiry and revocation.
Return only a stable provider subject as `userId`.

The current adapter returns `null` by design. Protected routes therefore return
`503 AUTH_NOT_CONFIGURED`; they do not accept anonymous writes or reads.

Do not use Cloudflare Access service tokens in the Android APK. Do not embed
Cloudflare API tokens or shared backend secrets in client code.

## Data safeguards

- D1 queries use prepared statements.
- Every query is scoped by the verified identity's `userId`.
- Idempotency is scoped to (owner_id, session_id); a different payload for an
  existing ID is rejected.
- Request bodies are limited to 32 KiB.
- The payload must identify measurements as HTTPS control-endpoint response
  time, never game-server ping.
- The schema stores no packet contents, match-server IPs or game account IDs.

## Local development

1. Select the identity provider and finish the authentication adapter.
2. Create a dedicated NOVA PING D1 database only after confirming the account,
   region/location strategy and expected cost.
3. Add a Wrangler configuration with a D1 binding named `DB`.
4. Apply `migrations/0001_initial.sql` to a local D1 database.
5. Add tests for unauthenticated access, account isolation, schema validation,
   idempotency, pagination, deletion and request-size limits.
6. Enable Workers Logs and Traces before any production deployment.

No remote database migration or deployment is authorized by this scaffold.
