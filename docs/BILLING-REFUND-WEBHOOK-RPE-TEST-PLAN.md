# NOVA PAY — Refund Provider Event RPE-01 to RPE-15

**Status:** test specification only. The RPC and account-isolation migration are not implemented. These cases are not marked PASS until executed against disposable PostgreSQL 17.

## Test fixture rules

- Apply the exact prerequisite migrations to a disposable PostgreSQL 17 database with the minimal Supabase Auth schema required by the existing Billing tests.
- Use synthetic users, accounts, orders, captures, refunds, and provider events only.
- Each independent test rolls back or uses a fresh database.
- Never execute these write tests against the live `nova-ping` project.
- Concurrency cases require two genuinely independent database sessions; a single-session SQL script is insufficient.
- Record SQLSTATE, final rows, lock waits, and whether the whole transaction committed or rolled back.

## Required cases

| ID | Scenario | Required assertion |
|---|---|---|
| RPE-01 | RPC privileges | `PUBLIC`, `anon`, and `authenticated` cannot execute; only `service_role` can. |
| RPE-02 | Unknown/inactive account | Reject before financial mutation; no event is marked processed. |
| RPE-03 | Test/live isolation | Identical provider event and refund identifiers in test and live accounts never cross-resolve. |
| RPE-04 | Valid digest and event identity | Lowercase 64-character SHA-256 accepted; malformed digest rejected. |
| RPE-05 | Exact duplicate | Same account, event ID, and digest after processing returns duplicate and causes no second mutation. |
| RPE-06 | Digest collision | Same account/event ID with a different digest is rejected and original digest remains immutable. |
| RPE-07 | Exact refund correlation | Match only by account-scoped provider refund ID; wrong account and unknown IDs do not mutate finance rows. |
| RPE-08 | Webhook-before-ID-binding race | Unmatched event is retained as recoverable; after reconciliation binds the ID, same-digest retry can process exactly once. |
| RPE-09 | Untrusted financial fields | RPC has no amount/currency/order/transaction/user mutation parameters; values are derived from locked database rows. |
| RPE-10 | Partial successful refund | Refund becomes succeeded; transaction remains succeeded and order remains paid while aggregate refunds are below capture. |
| RPE-11 | Final successful refund | When aggregate successful refunds equal capture exactly, transaction and order become refunded atomically. |
| RPE-12 | Over-refund | Aggregate reservations/successes cannot exceed capture; attempted excess rolls back the event and all related mutations. |
| RPE-13 | Provider failure and late events | Pending refund may become failed; late failure cannot downgrade success; late success cannot silently revive a failed refund. |
| RPE-14 | Transaction rollback | Inject failure after refund mutation but before event finalization; event, refund, transaction, and order changes all roll back. |
| RPE-15 | True concurrent workers | Two independent sessions process competing refunds/events for one capture; final aggregate never exceeds capture, no duplicate financial mutation occurs, and lock order avoids a persistent deadlock. |

## Required concurrency matrix

At minimum, use two sessions against one synthetic captured amount of 1,000 minor units:
- Session A attempts a 600-unit successful refund.
- Session B attempts a 500-unit successful refund.
- Both begin independently and overlap in time.
- Exactly one ordering may complete without exceeding the capture; the other must be rejected or left recoverable without partial financial mutation.
- Verify the final successful total is at most 1,000 and the event/refund state matches the committed outcome.

Also test two distinct events targeting the same refund concurrently, and replay one already-processed event from a second session.

## Pass criteria

- All 15 cases pass on the intended PostgreSQL version.
- RPE-15 evidence includes two session logs and final database state.
- No test depends on provider network calls or real credentials.
- SQL tests include explicit assertions and fail closed on unexpected success.
- CI runs the suite on every PR update.
- A test is not PASS merely because its SQL file parses or a static validator accepts it.

## Known limitations until implementation

The current live project has no checkout/refund records, no deployed Edge Functions, and no provider account registry. Existing C01-C10 tests exercise schema/test helpers, not a production refund webhook RPC. The proposed suite must be wired only after the RPC and account-isolation migration exist on the feature branch.
