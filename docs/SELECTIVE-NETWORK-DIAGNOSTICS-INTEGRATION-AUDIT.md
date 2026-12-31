# Selective Network Diagnostics Integration Audit

Date: 2026-12-31

## Scope

This audit compares the current `main` baseline (`83517c6cab77ae68f3c8c151638be680de386905`) with `fix/codm-projection-late-ocr-callback-v1`.

The integration branch is intentionally based on current `main`. No historical feature-stack merge or cherry-pick is performed.

## Findings

### ProtectedDnsResolver

The experimental branch adds DNS attempt/success/failure instrumentation and categorized UDP/TCP transport failures.

It also changes UDP socket initialization order:
- current main: create socket, bind local endpoint, call protection callback, then connect/send;
- experimental branch: create socket, call protection callback, then bind/connect/send.

The experimental implementation's comment assumes the protector may bind the socket to a selected physical network. That assumption must be verified against the actual callback implementation and Android behavior before adopting the ordering change.

The existing `ProtectedDnsResolverTest` is identical on both refs and verifies UDP resolution/cache, TCP retry after a truncated UDP response, and refusal to send when protection fails. It does not assert bind/protect ordering or diagnostic counters.

Decision: do not replace the resolver wholesale. Porting instrumentation requires its tracker API and focused tests, neither of which is present in current main.

### LocalSocks5UdpRelay

The experimental branch changes the relay's upstream socket/concurrency model and adds diagnostic counters. Current main serializes requests over one connected upstream socket, preserving a stable source port and preventing concurrent responses from being attributed to the wrong destination.

The existing `LocalSocks5UdpRelayTest` is identical on both refs. It verifies repeated datagrams and multiple destinations on one upstream socket, plus refusal to start if socket protection fails. It does not validate the experimental concurrent architecture.

Decision: retain current main behavior. Do not port the concurrency redesign without tests for response association, cross-destination isolation, packet loss/timeouts, queue saturation, and shutdown races.

### LocalSocks5Bridge

The experimental branch adds authentication, TCP connect, transfer, and close diagnostics. Those calls depend on `VpnDiagnostics` and `TunnelDataPathMetrics`, which are not present in current main at the paths used by the experimental branch.

Decision: do not copy the bridge file or its instrumentation independently. First establish and review the complete diagnostics model and its lifecycle/API dependencies on a separate change.

## Safe integration decision

No production source files are changed by this audit.

The following remain on current main:
- DNS socket lifecycle and protection ordering;
- serialized UDP upstream relay;
- existing SOCKS5 bridge lifecycle.

## Required next gates

1. Inspect the actual socket-protection callback and document whether it binds or only excludes sockets from the VPN.
2. Add a focused resolver test for the intended protection/bind ordering.
3. If evaluating concurrent UDP forwarding, add deterministic multi-destination response-association and shutdown tests before changing the architecture.
4. Introduce diagnostics as a separately reviewed, dependency-complete layer, then instrument DNS and SOCKS5 without replacing transport behavior.
5. Run Android CI and physical-device tunnel tests before proposing a PR for integration.

## Safety boundary

This branch is based on current main. No changes are made to main, no PR is opened, and no branch is merged by this audit.
