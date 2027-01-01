# SebPay Checkout v2 — Offline Contract Test Matrix v1

**Status:** Test specification only; no provider transport or payment execution
**Branch:** `integration/novaping-sebpay-checkout-v1`
**Prerequisite:** Written provider confirmation of REST origin, response envelope, XAF amount semantics, and idempotency rules.

This matrix defines synthetic tests to add before any sandbox integration. It does not establish SebPay behavior where the provider contract is still ambiguous.

## 1. Configuration and transport boundary

| Case | Synthetic setup | Expected result |
|---|---|---|
| CFG-01 | No endpoint configured | Producer unavailable; no network attempt |
| CFG-02 | Endpoint host not in the exact approved allowlist | Fail closed before request |
| CFG-03 | Non-HTTPS endpoint | Fail closed before request |
| CFG-04 | Live-key prefix in sandbox-only configuration | Reject configuration; do not send |
| CFG-05 | Test-key prefix with missing secret | Reject configuration; do not send |
| CFG-06 | Provider origin differs from confirmed sandbox origin | Reject configuration |
| CFG-07 | Request timeout before response | Persist/return ambiguous state `unknown`; do not create a replacement attempt automatically |

## 2. Create-session request validation

| Case | Synthetic order/session snapshot | Expected result |
|---|---|---|
| REQ-01 | Positive persisted amount, confirmed currency, valid redirect URL | Build request only from persisted snapshot |
| REQ-02 | Missing amount or non-positive amount | Reject locally; no request |
| REQ-03 | Currency not in the provider-confirmed allowlist | Reject locally; no request |
| REQ-04 | Redirect URL outside the app's configured allowlist | Reject locally; no request |
| REQ-05 | Caller attempts to override amount/currency/reference | Ignore caller override or reject; persisted snapshot remains authoritative |
| REQ-06 | Metadata contains secrets or unnecessary personal data | Reject or strip according to an explicit metadata allowlist |
| REQ-07 | Same stable order reference and identical canonical payload | Apply only the provider-confirmed idempotency behavior |
| REQ-08 | Same stable order reference but changed amount/currency/redirect | Reject locally as an invariant violation; never silently mutate an existing attempt |

## 3. Response-envelope and field validation

Run each case against every provider-confirmed response envelope. Do not treat the current helper's `success/data` fixture format as proof of Checkout v2 wire format.

| Case | Synthetic response | Expected result |
|---|---|---|
| RES-01 | Valid documented create response with HTTP 201 | Accept only after strict schema validation |
| RES-02 | Valid documented idempotent replay with HTTP 200 | Accept as replay; preserve correlation |
| RES-03 | Direct object where wrapper is expected, or wrapper where direct object is expected | Reject as contract mismatch |
| RES-04 | Missing session ID | Reject; preserve attempt as ambiguous if request may have reached provider |
| RES-05 | Missing or malformed checkout URL | Reject; do not expose redirect |
| RES-06 | Amount/currency/reference differs from persisted snapshot | Quarantine as mismatch; no paid state |
| RES-07 | Unknown session status | Preserve as unknown; do not grant entitlement |
| RES-08 | Invalid JSON, HTML error page, or oversized body | Bounded parse failure; redact body from logs |
| RES-09 | Provider error envelope with unknown code | Map to safe generic error; retain correlation ID if available |

## 4. Session lookup and payment confirmation

| Case | Synthetic lookup result | Expected result |
|---|---|---|
| GET-01 | `transaction_status=pending` | Keep order unpaid |
| GET-02 | `transaction_status=rejected` | Keep order unpaid; record rejection |
| GET-03 | `transaction_status=approved` and exact order/reference/amount/currency match | Eligible for the separately reviewed verified-payment finalizer |
| GET-04 | `approved` but reference differs | Quarantine; no entitlement |
| GET-05 | `approved` but amount or currency differs | Quarantine; no entitlement |
| GET-06 | Session says `completed` but transaction status absent | Not sufficient to mark paid |
| GET-07 | Redirect callback claims success without verified lookup | Ignore for payment state |
| GET-08 | Lookup timeout or provider 5xx | Keep state unknown; retry lookup with bounded backoff |

## 5. Logging and security assertions

- Never log public or secret API keys, authorization headers, full customer payloads, or unredacted provider response bodies.
- Never accept a provider URL supplied by a client or callback.
- Never allow a redirect URL or callback URL to change after the persisted order snapshot is reserved.
- Never equate session creation, session completion, or browser redirect with verified payment.
- Never grant entitlement on an unverified webhook or lookup.
- Preserve provider session ID, stable merchant reference, and local attempt identity as separate correlation fields.
- Ensure retry handling cannot create duplicate local orders or silently change the amount.

## 6. Exit criteria

The test suite is ready for implementation only when all of the following are documented by SebPay or verified against an official provider contract:

1. Exact sandbox origin for both POST and GET.
2. Exact POST and GET JSON envelope.
3. XAF support and amount precision for the relevant merchant account.
4. `external_reference` idempotency and parameter-equivalence rules.
5. Complete session/transaction status transition table.
6. Checkout webhook signature and event schema.

Until then, tests in this matrix remain synthetic contract tests. No live credentials, real transactions, production deployment, or entitlement activation are part of this work.
