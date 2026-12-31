# Android socket protection callback — validation matrix

## Scope

This document audits the callback wiring in `NovaVpnService.kt` on
`fix/gni-resume-anr-v1` (commit `baa7a18307c93eb4c1d4110c978a0065de1e92b8`).
That service implementation is not present on the current `main` commit
`83517c6cab77ae68f3c8c151638be680de386905`. These findings must not be
interpreted as proof that main contains or runs this VPN implementation.

## Callback decision flow

The service computes:

- `allowedVpnPackages = setOf(gamePackage)`
- `upstreamSocketsRequireProtection = VpnRoutingPolicy.requiresSocketProtection(packageName, allowedVpnPackages)`

With the current per-app allowlist, NOVA PING's own process is excluded from the
VPN, so its upstream sockets do not call `VpnService.protect()`. If the app is
included in the allowlist (or the allowlist is empty), the callback calls
`protect(socket)` before connect/send. A false result or exception is rejected.
When Mobile Data Lock is enabled, the callback then attempts
`preferredMobileNetwork.bindSocket(socket)`; a bind failure is also rejected.

For DNS UDP, `ProtectedDnsResolver` binds the datagram socket locally before
calling the injected protection callback, then sends only if the callback
succeeds. For DNS TCP, the callback runs before connect. The SOCKS5 TCP and UDP
components likewise inject the callback before upstream use.

## Existing automated coverage

The branch already contains JVM tests for:

- `SocketProtectionGuard`: invalid preconditions, successful protection,
  Android rejection, and exception classification without fail-open behavior.
- `VpnRoutingPolicy`: allowlisted game routing, app exclusion, empty allowlist,
  and app inclusion.
- `ProtectedDnsResolver`: UDP bind-before-protect ordering, no DNS send after
  protection failure, and TCP fallback after truncated UDP response.

These tests validate the pure decision/guard logic and resolver ordering. They
do not invoke Android's real `VpnService.protect()` or
`Network.bindSocket()`.

## Required Android device validation (not yet performed)

Run only on a test device with explicit VPN consent and a selected test app.
Record Android version, network transport, Mobile Data Lock state, tunnel state,
and callback outcome. Do not collect endpoint addresses or credentials.

| Case | App allowlist | Mobile Data Lock | Expected result |
|---|---|---|---|
| A | Game only (normal per-app mode) | Off | NOVA PING upstream socket bypasses protect by allowlist policy; no fail-open path |
| B | Game only (normal per-app mode) | On | Upstream socket bypasses protect and binds to the selected cellular Network |
| C | NOVA PING included | Off | protect() is called before connect/send; false/exception rejects socket |
| D | NOVA PING included | On | protect() succeeds first, then Network.bindSocket(); either failure rejects socket |
| E | Any mode | On, selected Network lost | Socket creation/use fails closed; no silent fallback to Wi-Fi |
| F | Any mode | Off | No Network.bindSocket() call is required |

For each case, verify both TCP and UDP paths where the corresponding operation
is available. Confirm no socket is used after a rejected protection or bind
result. Repeat tunnel stop/start to check that no stale Network or socket state
is reused.

## Integration decision

No production networking code is changed by this audit. Do not change
bind/protect ordering based on JVM tests alone. Only consider a production
change after the Android device matrix has been executed and its observations
are recorded. Keep this work isolated from `main`; no merge is implied.
