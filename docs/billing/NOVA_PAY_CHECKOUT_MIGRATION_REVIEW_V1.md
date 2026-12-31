# NOVA PAY — Checkout migration review and concurrency test plan v1

**Status:** Proposal only; no migration applied.  
**Depends on:** Billing core, integrity v1, state transitions v1 and hardening v2.  
**Proposed migration:** `docs/billing/proposals/20261231_checkout_idempotency_sessions_v1.sql`  
**SQL regression suite:** `docs/billing/proposals/checkout_idempotency_sessions_v1.sql`

## 1. Scope

The proposal adds durable checkout request fingerprints, immutable provider-account/environment binding, a separate checkout-session attempt ledger, exact provider-event-to-session linkage, and a server-only reservation primitive. It does not add provider adapters, webhook authentication, a checkout HTTP endpoint, entitlement logic, a worker, or a real payment path.

## 2. Design decisions

- Keep the existing unique `(user_id, idempotency_key)` constraint.
- Add a versioned SHA-256 request fingerprint to the order. Columns remain nullable during compatibility rollout; every new checkout writer must populate them. A later cutover migration may enforce NOT NULL after legacy rows are accounted for.
- Bind provider code, opaque merchant-account key and sandbox/production environment to the order. Once assigned, this binding is immutable.
- Keep provider checkout-session reference distinct from `orders.provider_reference` and `transactions.provider_transaction_id`.
- Persist each provider session attempt in `billing.checkout_sessions`.
- Bind `provider_events.checkout_session_id` to the exact attempt when known.
- Keep `unknown` active. Provider timeouts must not allocate a second attempt.
- A database reservation function locks the order row, reuses an active unresolved attempt, or allocates the next attempt after the previous one is terminal.
- The function creates only a durable reservation; it never contacts a provider and never marks an order paid.

## 3. Locking and race protocol

The reservation function performs `SELECT ... FOR UPDATE` on the order before reading active sessions or computing `MAX(attempt_number) + 1`. All callers for one order serialize on that row lock. The unique `(order_id, attempt_number)` constraint and one-active-session partial unique index are independent backstops.

Required transaction behavior:

1. Authenticate the user and resolve plan, price, payment method, provider account and environment in trusted server code.
2. Compute the canonical fingerprint.
3. Insert the order using the existing user/key unique constraint.
4. On key conflict, load the existing order for that user and compare fingerprint version/digest. Mismatch is HTTP 409; match returns the existing order/session state.
5. In the same trusted server operation, call the reservation function. It returns the existing unresolved session ID or creates one attempt.
6. Commit the reservation before remote provider I/O.
7. Call provider outside the database transaction using the persisted provider idempotency key.
8. On timeout, retain `unknown` and reconcile the same provider idempotency key; do not allocate a new attempt.
9. Only verified provider evidence can advance the financial order/capture. Redirect success is not payment evidence.

The SQL function does not itself authenticate a user or compare request fingerprints; its execute grant is restricted to service_role. The Edge Function must perform those checks before invoking it.

## 4. Session states and retry policy

| State | Meaning | Can reserve a replacement? |
|---|---|---|
| creating | Attempt persisted; provider request may be in flight | No |
| ready | Provider session exists and continuation is available | No |
| pending | Payment may be in progress | No |
| unknown | Provider outcome ambiguous; reconciliation required | No |
| expired | Expiry and non-payability confirmed | Yes |
| failed | Provider definitively rejected creation | Yes |
| superseded | Explicitly replaced under safe provider semantics | Yes |
| completed | Order finalized from verified capture | No |

A replacement attempt receives a new provider idempotency key and incremented attempt number. The order's commercial snapshot and request fingerprint remain unchanged. A provider account/environment switch is not allowed for an existing order.

## 5. Compatibility and rollout findings

- The existing hardening trigger makes order identity and idempotency key immutable. The proposal adds separate triggers for the new fingerprint and provider account/environment fields rather than replacing the existing hardening trigger.
- The existing integrity trigger requires transaction provider code and order provider reference to match. The checkout-session reference is not substituted for that order reference.
- Existing order fixtures and possible historical rows may not have fingerprints. The proposal keeps columns nullable for rollout; new checkout code must reject fingerprint-less orders for checkout reservation.
- Existing tests that create orders without a provider binding remain valid because the binding is assigned only by the reservation function.
- The proposed function sets provider code/account/environment once, while holding the order lock. The existing hardening trigger permits initial provider assignment and prevents subsequent changes.
- Provider-event session linkage is nullable to preserve older events and events not yet resolved to a session.
- No raw provider response, card data, OTP, secret, or plaintext checkout URL is persisted. The URL field is ciphertext-only and optional.

## 6. Mandatory disposable-PostgreSQL concurrency tests

The SQL regression file covers sequential invariants. The following tests require two or more independent database connections. A Python/psycopg harness exists at `docs/billing/proposals/test_checkout_concurrency_v1.py` and is wired into the disposable PostgreSQL 17 workflow. All eight scenarios passed in GitHub Actions run [#12](https://github.com/masperonova-del/NOVA-PING-/actions/runs/53018310371), against commit `a644e03efc661ba8339d25dc89b89950806fc7fe`. CKS-06 models recovery after a durable local reservation; it does not call or emulate a real provider:

### CKS-01 — simultaneous identical reservation

- Create one order with fingerprint and provider binding unset.
- Open two independent transactions for the same order.
- Call the reservation function concurrently.
- Assert both calls return the same session UUID.
- Assert exactly one row exists and attempt_number = 1.

### CKS-02 — reservation racing with an unresolved timeout

- Create attempt 1 and set it to unknown.
- Race two reservation calls.
- Assert both return attempt 1; no attempt 2 exists.

### CKS-03 — replacement after confirmed expiry

- Set attempt 1 to expired in a committed transaction.
- Race two reservation calls.
- Assert both return the same new attempt 2; exactly two historical rows exist.

### CKS-04 — distinct provider account/environment

- Bind order to sandbox account A.
- Concurrently attempt reservation with account B/production.
- Assert mismatch is rejected and no second session is inserted.

### CKS-05 — order fingerprint conflict

- Race two checkout order requests using the same user/key but different canonical fingerprints.
- Assert one order wins, the other gets a deterministic conflict, and no second order/session is created.

### CKS-06 — provider call crash windows

- Simulate worker crash after reservation but before provider call.
- Simulate provider-side session creation followed by worker crash before local persistence.
- Assert recovery uses the same persisted provider idempotency key and does not allocate another attempt.

### CKS-07 — late event from superseded attempt

- Create attempt 1, expire/supersede it, then attach a verified late-success event to attempt 1.
- Assert the event remains bound to attempt 1 and is routed to reconciliation; no duplicate entitlement is granted.

### CKS-08 — terminal finalization

- Attempt to mark a session completed without a paid/refunded order and capture.
- Assert deferred constraint failure at commit.
- In a disposable transaction, finalize verified capture + order + session together and assert commit succeeds.

## 7. Known limitation before implementation

The provider-account key is opaque and must map to adult/company-managed merchant configuration. No provider is selected. The provider's idempotency retention, session retrieval, expiry, late-payment and signature-verification semantics must be confirmed from official documentation before a real adapter is built.

## 8. Approval gates

1. Review this SQL against the exact migration head and all existing regression tests.
2. Run the proposal only on a disposable PostgreSQL 17/Supabase-compatible database.
3. Eight independent-connection scenarios passed in disposable PostgreSQL 17. CKS-06 models local crash/recovery around a durable reservation; it does not call or emulate a real provider.
4. Add fingerprint comparison to the trusted checkout service before any provider call.
5. Review legacy-row rollout, backup and rollback.
6. Only after these gates may a real migration be considered for an explicitly authorized deployment.

No production Supabase write, migration apply, provider onboarding, secret, deployment, or payment is authorized by these files.
