# NOVA PING — WireGuard relay transport decision (v1)

## Decision

Use the maintained WireGuard Android GoBackend as a **separate tunnel mode**, not as a second layer inside the existing HEV tunnel.

The upstream GoBackend creates its own Android `VpnService.Builder` TUN descriptor, passes that descriptor to wireguard-go, and protects the WireGuard transport sockets. It also maps `IncludedApplications` from the WireGuard interface configuration to Android's per-app allowlist. This is a complete VPN ownership path; it cannot consume the already-established HEV TUN descriptor through the public GoBackend API.

## Consequences

- HEV and GoBackend must never be started concurrently.
- A future mode switch must stop the current owner, wait for its TUN and service lifecycle to finish, then start the other owner.
- The WireGuard mode must keep the selected game package as the only included application.
- The relay endpoint's public key authenticates the peer; the endpoint's DNS name/IP and UDP port are configuration, not proof that a relay is deployed or reachable.
- TCP and UDP game traffic are carried as IP traffic through WireGuard; both still require end-to-end device/server testing.
- The current NOVA PING HEV packet-metadata path is not automatically available in GoBackend mode. Do not report HEV metadata as if it came from WireGuard mode.

## Config factory added in this milestone

`WireGuardConfigFactory` validates key sizes, interface CIDR, numeric DNS servers, endpoint syntax, port, selected package, and keepalive range. It generates a transient client config with full IPv4/IPv6 routes and `IncludedApplications` for the selected game only.

The generated text contains the interface private key. It must remain in memory only and must never be logged, persisted, or committed.

## Not yet implemented

- No WireGuard GoBackend tunnel is started by this change.
- No remote server is deployed and no endpoint or private key is supplied.
- No Android service ownership switch is wired into the UI or `NovaVpnService`.
- No physical-device, TCP/UDP, CODM latency, or performance claim is made.

## Next acceptance gate

1. Provision a controlled relay endpoint and generate separate client/server keys.
2. Integrate GoBackend as an exclusive tunnel owner, with explicit Android consent and user start/stop.
3. Verify selected-app-only routing, socket protection, revoke, network changes, and recovery.
4. Verify TCP and UDP traffic to controlled test destinations.
5. Compare repeated CODM match measurements against the existing baseline only after the tunnel is stable.
