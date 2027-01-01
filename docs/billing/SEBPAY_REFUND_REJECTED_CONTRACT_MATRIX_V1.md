# SebPay refund rejected / aggregate contract matrix v1

Status: offline characterization plan only. This document does not define SebPay's public contract and does not authorize a production-code change.

## Scope

Characterize the existing NOVA PING refund webhook path across:
- `refund.approved` and `refund.rejected`;
- absent, null, zero, positive-partial and positive-full aggregate refund snapshots;
- duplicate delivery, stale events, local correlation failures and concurrent deliveries.

All fixtures must be synthetic. Do not call SebPay, use merchant credentials, mutate a live Billing database, or deploy migrations.

## Contract evidence boundary

The repository currently encodes these assumptions:
1. A webhook has `refund.payment_refund.status` equal to `partial` or `full`, with a positive numeric `amount` and non-empty `currency`.
2. A read-only payment snapshot has a non-null refund object with the same status, amount and currency as the webhook.
3. The SQL wrapper requires a positive aggregate amount and status `partial` or `full`, then compares the aggregate to the local sum of successful refunds.

These are implementation constraints, not verified statements about SebPay. The exact payload and read-after-rejection semantics remain unconfirmed until SebPay supplies an authoritative schema or signed example.

## Characterization matrix

| ID | Synthetic case | Current implementation expectation | Contract status |
|---|---|---|---|
| REJ-01 | First refund rejected; `payment_refund` absent | Parser rejects with `invalid_refund_event` (HTTP 400) | Provider shape unknown |
| REJ-02 | First refund rejected; `payment_refund: null` | Parser rejects with `invalid_refund_event` (HTTP 400) | Provider shape unknown |
| REJ-03 | First refund rejected; aggregate amount is 0 | Parser rejects because amount must be greater than 0 | Provider shape unknown |
| REJ-04 | First refund rejected; aggregate positive but local successful-refund total is 0 | SQL v2 rejects the aggregate mismatch; handler returns HTTP 503 | Depends on provider's aggregate semantics |
| REJ-05 | Refund rejected after an earlier successful partial refund; aggregate equals the earlier successful total and remains partial | Can pass the aggregate gate if the read-only provider snapshot agrees; v1 marks the current refund failed | Requires provider confirmation |
| REJ-06 | Refund rejected after an earlier successful refund; provider snapshot omits refund aggregate | Sandbox adapter rejects the snapshot or aggregate comparison | Provider shape unknown |
| APP-01 | Approved partial refund; aggregate equals local successful total after applying event | Expected to process if all identities and amounts match | Existing synthetic happy path |
| APP-02 | Approved full refund; aggregate equals captured amount and local successful total | Expected to process if all identities and amounts match | Existing SQL state-machine intent |
| REP-01 | Same event ID and same payload delivered again after processing | Expected duplicate; HTTP 200 | Existing handler behavior |
| REP-02 | Same event ID reused with a different payload digest | SQL rejects digest mismatch; handler returns HTTP 503 | Existing fail-closed behavior |
| STALE-01 | Rejected event arrives after the refund is already succeeded | v1 returns ignored; handler acknowledges HTTP 200 | Existing state-machine behavior |
| CON-01 | Two distinct successful refunds concurrently complete a capture | Must serialize and never exceed captured amount | Existing concurrency test should be run |
| CON-02 | A success event arrives for a refund already marked failed | v1 returns conflict; handler returns HTTP 503 | Retry-loop risk; policy needs design |
| COR-01 | Provider refund ID is not bound to a local refund in the merchant account | Returns unmatched; handler returns HTTP 503 | Retryability depends on provider policy |

## Required test layers

### TypeScript parser
- Preserve the existing positive-aggregate approval case.
- Characterize rejected events with absent, null, zero and positive aggregates.
- Assert the precise parser result; do not silently normalize unknown provider shapes.

### Sandbox snapshot adapter
- Test `refund: null`, absent `refund`, zero aggregate, positive partial and positive full.
- Test agreement and disagreement between webhook aggregate and read-only snapshot.
- Keep the adapter read-only and pinned to the sandbox origin.

### Orchestrator and HTTP handler
- Assert that no RPC is called after identity, amount, currency or aggregate mismatch.
- Assert the HTTP status for processed, duplicate, ignored, unmatched, conflict and thrown errors.
- Test the bounded-body path independently from refund-contract tests.

### SQL state machine
- Add synthetic cases for failed refund with zero successful aggregate, failed refund after prior partial success, and success-after-failure conflict.
- Verify transaction rollback on aggregate mismatch.
- Run the existing concurrency scenario in a disposable PostgreSQL database before treating it as verified.

## Open questions for SebPay

1. For `refund.rejected`, is `refund.payment_refund` always present?
2. If present, does its amount represent successful refunds only, and can it be zero?
3. What status is returned when no refund has succeeded: omitted, null, zero, `none`, or another value?
4. Does the payment lookup endpoint expose the same aggregate after a rejected refund?
5. What are the exact retry and acknowledgement expectations for webhook HTTP 4xx and 5xx responses?
6. Can a refund event be delivered before the payment lookup endpoint reflects the same state?

## Exit criteria before changing production logic

- Obtain an authoritative SebPay schema or signed sandbox examples for both approved and rejected events.
- Confirm the payment lookup response after first rejection and after a rejection following a partial success.
- Agree on terminal versus retryable treatment of `conflict` and `unmatched`.
- Add tests for confirmed provider shapes and run the TypeScript and SQL suites.
- Keep all changes on a feature branch and review through a pull request. No merge, deployment or live payment is part of this matrix.
