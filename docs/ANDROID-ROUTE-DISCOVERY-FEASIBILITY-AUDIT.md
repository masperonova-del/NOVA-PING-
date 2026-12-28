# Route Discovery Feasibility Audit — Android / NOVA PING

## Status

Design and feasibility audit only. No traceroute implementation, probe traffic, routing changes, manifest changes, or APK changes are included.

## Executive finding

A limited, user-triggered route diagnostic appears technically feasible on Android without assuming root access, but it is not yet validated on the TECNO CK6 / Android 14. The likely implementation path is a native socket probe with controlled IPv4 TTL and Linux extended-error-queue handling. Availability of an unprivileged ICMP datagram socket and delivery of router ICMP errors must be tested on the actual device and network.

This would report the path observed by NOVA PING's diagnostic probes. It would not prove the exact path taken by CODM packets.

## Platform evidence

### Android network selection and VPN interaction

- Android's `Network.bindSocket()` binds an individual socket to a selected `Network`; the socket must not already be connected. This gives a supported way to choose the Wi-Fi or cellular network for a diagnostic socket when the app has a valid `Network` handle.
- `VpnService.protect()` explicitly exempts a socket from the active VPN. Android documents this for tunnel sockets to prevent routing loops. If NOVA PING uses it for diagnostics, the UI and report must state that the probe bypassed the VPN; it must not be presented as measuring the VPN path.
- These are distinct choices: bind to the selected underlying network, or deliberately route through the VPN. A diagnostic must record which mode it used.

References:
- Android `Network.bindSocket()`: https://developer.android.com/reference/android/net/Network#bindSocket(java.net.DatagramSocket)
- Android `VpnService.protect()`: https://developer.android.com/reference/android/net/VpnService#protect(java.net.DatagramSocket)

### TTL and ICMP response handling

- Android's AOSP `ping` implementation first attempts an ICMP datagram (ping) socket and falls back to a raw ICMP socket only when it can enable the required capability. This demonstrates that the platform has an unprivileged ICMP-socket path in supported configurations, but does not guarantee that every application UID, OEM build, or network permits it.
- A practical Linux/Android traceroute design can use a ping datagram socket, set IPv4 TTL, enable `IP_RECVERR`, then read asynchronous ICMP errors from `recvmsg(MSG_ERRQUEUE)`. This requires native socket-level handling; the exact API/constants and behavior must be checked against the app's NDK/SDK and tested on-device.
- Raw sockets must not be assumed available to an ordinary app. The implementation must not require root, elevated capabilities, shell execution, or a bundled external traceroute binary.

References:
- AOSP Android `ping.c` showing ICMP datagram socket and capability-gated raw-socket fallback: https://android.googlesource.com/platform/external/iputils/+/refs/tags/android-security-15.0.0_r16/ping.c
- Android NDK/Linux socket approach is a feasibility hypothesis until verified against the project's supported ABI/toolchain and the actual device.

## Recommended experiment before implementation

Run a small isolated prototype on the TECNO CK6 / Android 14, on the user's Wi-Fi first:

1. Open an unprivileged ICMP datagram socket; record success or the exact errno.
2. Set IPv4 TTL on the socket and verify the option is accepted.
3. Enable extended ICMP error reporting and receive one controlled hop-expiry response through the error queue.
4. Repeat with a small bounded hop limit and strict per-hop timeout; stop immediately on user request.
5. Repeat on mobile data only if the Wi-Fi prototype passes.
6. Test separately with VPN inactive and VPN active. In VPN-active tests, explicitly select either the underlying network via a bound socket or the VPN path; never mix the two in one result.
7. Verify behavior when routers do not respond, rate-limit ICMP, or the carrier hides internal hops.

The prototype must be low-rate, foreground, user-initiated, bounded in duration and probe count, and must not run during a CODM match. No probes should be sent to a candidate game endpoint until a separate test plan is approved.

## Data and result contract

For each hop, preserve only:
- hop index / TTL;
- responding router address when present;
- probe RTT;
- response class (time-exceeded, destination-reached, unreachable, timeout, local socket error);
- network identity and route mode (underlying Wi-Fi, cellular, or VPN);
- timestamp and probe implementation version.

A timeout means **no response observed**, not that a hop does not exist. A responding router address is an observed ICMP responder, not necessarily a stable physical router identity. Do not infer packet loss at that hop from isolated missing replies; intermediate routers may deprioritize control-plane responses while forwarding traffic normally.

## Critical limitations

- The probe route can differ from the CODM flow because of destination, protocol, port, policy routing, VPN treatment, ECMP, NAT, carrier routing, and server-side load balancing.
- UDP/ICMP diagnostic probes are not CODM UDP packets and do not reproduce the game's traffic characteristics.
- ICMP may be filtered or rate-limited. Carrier-grade NAT can hide internal carrier hops.
- IPv6 requires a separate hop-limit and ICMPv6 implementation; this audit makes no IPv6 support claim.
- A public endpoint or a recurring observed game endpoint is not automatically a confirmed match server.
- No route report may claim “CODM route” unless the app has independent evidence that the exact game flow and probe path are equivalent. This audit provides no such evidence.

## Decision

Proceed only to the isolated device feasibility prototype after the OCR recording gate is addressed or in a separately approved test window. Do not integrate route probing into the live game path, do not alter VPN routing, and do not make optimization decisions from traceroute output alone.

## Explicit non-findings

This audit does not establish the CODM match-server address, exact match route, or in-game RTT. It does not establish that the required ICMP socket/error-queue behavior works on the TECNO CK6. No application code has been changed.
