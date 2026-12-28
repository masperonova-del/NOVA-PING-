# Route Probe Prototype Gate — NOVA PING

## Current decision

Do not add a Java-only UDP traceroute and label it as hop discovery. The Java datagram API does not provide a portable contract for retrieving the source address and ICMP type/code of intermediate Time Exceeded responses. A timeout or `PortUnreachableException` is insufficient to identify a hop.

The existing app already has a JNI boundary for the pinned HEV library, but the route-probe native build integration and ABI packaging path have not yet been located and verified from the files inspected in this audit. The expected `app/src/main/cpp/CMakeLists.txt` path does not exist. Do not assume that HEV's existing native library can safely absorb a separate route-probe implementation.

## Existing source facts

- `RouteProbe.kt` uses HTTPS over ordinary TCP sockets and reports DNS/TCP/TLS/HTTP phases only.
- `HevMetadataNative.kt` exposes JNI methods for the existing HEV metadata queue and transfer counters. It is not a generic route-probe API.
- `app/src/main/AndroidManifest.xml` currently declares Internet and network-state permissions; it does not declare a route-probe service. A bounded foreground service is not required for a short, user-triggered diagnostic while the activity is visible.
- No app code currently calls an ICMP/TTL hop-discovery implementation.

## Minimum safe prototype requirements

The first prototype must be isolated from the live VPN and CODM session.

1. Identify the actual NDK/CMake/Gradle native build and ABI packaging files before adding native code.
2. Implement a separate JNI module or library; do not modify HEV's tunnel engine or the existing metadata queue.
3. Use an unprivileged ICMP datagram socket where supported. Do not depend on raw sockets, root, shell binaries, elevated capabilities, or hidden APIs.
4. Bound each run to a user-selected destination, a small hop ceiling (maximum 8), at most 2 probes per hop, and a short per-probe timeout (maximum 1 second). Provide a visible Cancel action.
5. Bind each probe socket to the explicitly selected Android Network before connecting/sending. Record whether the selected Network represents the VPN or the underlying Wi-Fi/cellular path. Never call `VpnService.protect()` implicitly.
6. Record hop TTL, response class, responder address if available, RTT, timeout, and local socket error. A timeout must be rendered as "no response observed", never as a missing router.
7. Do not probe a CODM endpoint during a live match. Do not infer a CODM route from a public test destination.
8. Add native unit tests for response decoding and bounds, Kotlin tests for result aggregation and cancellation, and ABI packaging checks.
9. Validate first on TECNO CK6 / Android 14 with VPN off. Only after success, repeat on Wi-Fi and cellular, then separately test VPN routing modes.
10. Keep this experiment out of production optimization decisions until its output is stable and its route limitations are clearly shown.

## Required stop conditions

Stop and report the exact errno/result if:
- unprivileged ICMP datagram socket creation is denied;
- TTL setting is unsupported;
- ICMP error-queue delivery is unavailable;
- the responder address/type cannot be reliably decoded;
- binding to the requested Android Network fails;
- the test causes instability or measurable disruption.

Do not silently switch to raw sockets, root, shell commands, another network, or the active VPN.

## Acceptance criteria

The prototype can be called successful only if it:
- runs without root or privileged permissions;
- obeys destination, hop, probe-count, timeout, and cancellation bounds;
- returns decoded ICMP hop responses on the target device;
- identifies its actual network path;
- never reports a timeout as a router;
- has tests for all result classes and resource cleanup;
- is tested without running CODM and causes no VPN/routing changes.

## Explicit non-findings

This document does not establish that the target device or carrier permits the required socket behavior. It does not establish CODM's match-server address, its exact route, or in-game RTT. No native probe code, app behavior, manifest, or APK was changed.
