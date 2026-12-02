# NOVA RELAY — Architecture gate (v1)

## Purpose

Define the minimum safe contract for introducing a remote relay into NOVA PING.
This milestone does not deploy a relay server and does not activate remote routing.

## Verified current boundary

- Android `VpnService` creates the local TUN interface.
- HEV consumes that TUN interface and currently connects to a loopback SOCKS5 bridge.
- The loopback bridge opens destination TCP/UDP sockets through the phone's selected physical underlay.
- Therefore the current bridge is local plumbing, not a remote gateway.
- A remote SOCKS5 endpoint must not be treated as secure merely because it uses a username and password. SOCKS5 authentication alone does not encrypt the transport.

## Non-negotiable requirements

1. Remote transport must provide encryption and authenticated server identity.
2. TCP and UDP forwarding must both be supported and independently tested.
3. The remote server must have an explicit health check and a stable candidate identity.
4. Relay credentials and private keys must never be logged or committed.
5. Only the selected game package may enter the game tunnel.
6. Android VPN consent and a separate in-app user action are required.
7. A physical-network change invalidates the comparison evidence and aborts activation.
8. Failure must stop the candidate path and restore ordinary connectivity; no silent fallback may be reported as a successful relay.
9. HTTPS control measurements must remain distinct from actual CODM match-server latency.

## Protocol decision

The existing HEV-to-local-SOCKS5 arrangement does not itself provide an encrypted remote transport. The repository includes a WireGuard Android library dependency, but the presence of that dependency does not prove that a compatible remote relay can be integrated into the current HEV TUN lifecycle. A second simultaneous Android `VpnService` cannot be assumed.

Consequently, v1 deliberately does not hard-code a remote SOCKS5 endpoint or claim WireGuard interoperability. The protocol adapter must be selected and validated against the actual Android TUN ownership model before implementation.

## Readiness gate

`RelayActivationGate` rejects incomplete endpoints, unencrypted transport, unverified server identity, missing UDP support, failed health checks, changed physical networks, missing Android VPN consent, and missing user approval.

Even when every check passes, the gate returns `canStartTunnel = false`: the remote tunnel connector is a separate implementation milestone and must not be implied by configuration validation.

## Acceptance criteria for the next milestone

- A documented and reproducible server-side deployment.
- A selected encrypted transport compatible with the existing single-TUN Android lifecycle.
- End-to-end TCP and UDP test traffic to controlled destinations.
- Correct `VpnService.protect()` handling for transport sockets.
- Connect, disconnect, revoke, underlay-change, server-loss, and recovery tests.
- CI green plus physical-device validation before any claim of gaming improvement.
