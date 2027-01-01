# Existing RouteProbe Scope Audit — NOVA PING

## Status

Read-only source audit of `app/src/main/java/com/novaping/app/RouteProbe.kt` on branch `design/game-reported-ping-observer-v1`. No application code or routing behavior was changed by this audit.

## What the current implementation measures

The existing `RouteProbe.measure()` accepts HTTPS endpoints only and measures:

- DNS resolution duration;
- sequential TCP connection attempts and the winning connection duration;
- TLS handshake duration with HTTPS hostname verification;
- time until the HTTP status line is received;
- HTTP status and classified failures;
- selected Android `Network` when one is supplied.

The implementation creates ordinary TCP sockets, wraps the connected socket in TLS, sends an HTTP GET, and reads the response status line.

The source comment explicitly describes these as fresh HTTPS connections to public control endpoints, not game servers.

## What it does not measure

The current implementation does not:

- set IPv4 TTL or IPv6 hop limit;
- send ICMP Echo or UDP traceroute probes;
- enable `IP_RECVERR` or consume `MSG_ERRQUEUE`;
- collect intermediate router addresses;
- measure hop-by-hop RTT;
- identify a CODM match server;
- reconstruct the path taken by CODM traffic.

Therefore, the existing `RouteProbe` is an HTTPS phase-latency probe, not a traceroute implementation. Its measurements must not be presented as route hops or as in-game ping.

## Network binding and VPN interpretation

When an Android `Network` is passed, DNS resolution uses `network.getAllByName()` and the TCP socket is created through `network.socketFactory`. This selects the supplied Android network context for the probe.

This behavior must not be conflated with `VpnService.protect()`, which deliberately exempts a socket from the VPN. The report should identify the actual selected `Network` and whether the probe is intended to traverse the VPN or an underlying network. Do not silently change this behavior as part of route discovery.

## Existing test coverage

`RouteProbeModelTest` validates completion semantics, HTTP success classification, phase statistics, TCP address-attempt aggregation, and missing-phase behavior. It does not test TTL, ICMP, router discovery, or hop-response classification.

## Recommended architecture boundary

Keep the current HTTPS `RouteProbe` unchanged as the public-endpoint transport diagnostic.

If a route diagnostic is approved later, introduce a separate component with a separate result model, such as `HopProbe`, so that:
- hop response types cannot be confused with HTTPS phases;
- timeouts are recorded as no response observed, not missing routers;
- probe network binding and VPN path mode are explicit;
- probe route uncertainty is shown in every report;
- no probe is run during a CODM match or automatically against an unverified game endpoint.

## Decision

No traceroute code should be inserted into `RouteProbe.kt`. The next implementation gate is a minimal, isolated on-device socket feasibility test on the TECNO CK6 / Android 14. The test must first establish whether the required unprivileged ICMP socket and error-queue behavior are available on that device. If that fails, record the exact platform error and stop; do not fall back to root, privileged raw sockets, shell commands, or hidden routing changes.

## Explicit non-findings

This audit does not establish that a hop-probe prototype will work on the user's device or carrier. It does not establish the CODM server address, CODM route, or in-game RTT. No APK or runtime behavior has been changed.
