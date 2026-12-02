# WireGuard exclusive Android lifecycle

## Implemented in this change

- Register the maintained `GoBackend.VpnService` implementation in the Android manifest.
- Add an in-memory `WireGuardEngine` adapter around `GoBackend.setState()`.
- Parse the transient configuration with WireGuard's own parser before requesting a tunnel.
- Require Android VPN consent before start.
- Require the HEV tunnel's last published state to be absent, `stopped`, or `replaced`; `starting`, `ready`, `error`, and unknown states fail closed.
- Require exactly one included application and reject routing NOVA PING itself.
- Require that the configured game package is installed and that the profile has exactly one peer.
- Keep configuration text (including the private key) in memory only. Do not log or persist it.
- Add unit tests for the exclusive-start and single-app gates.

## Important lifecycle boundary

The WireGuard backend owns its own Android `VpnService` and TUN descriptor. It is not layered over the HEV TUN. The adapter refuses to start while the last HEV state indicates an active or uncertain tunnel. The caller must stop HEV and wait for its final `stopped` state before calling `WireGuardEngine.start()`.

The current application UI does not yet invoke this adapter. This change therefore prepares and compiles the backend boundary; it does not activate a tunnel during app startup.

## Not implemented or verified

- No remote relay server, endpoint, or client key has been provisioned.
- No tunnel can be started with a real peer configuration yet.
- No automatic UI mode switch between HEV and WireGuard exists.
- No device, TCP/UDP, CODM connectivity, latency, or performance test has been performed.
- No improvement to CODM ping is claimed.

## Next gate

Provision a controlled relay, securely provision client credentials, then add an explicit user-driven mode switch that stops HEV, waits for its final state, obtains Android VPN consent, and starts WireGuard. Verify revocation, network changes, recovery, per-app isolation, and TCP/UDP traffic on a physical device before making any performance claim.

## Manifest compatibility note

The GoBackend VPN service is declared with `android:exported="false"`, matching the WireGuard library manifest. This service is started internally by the GoBackend; it is not an externally addressable component.
