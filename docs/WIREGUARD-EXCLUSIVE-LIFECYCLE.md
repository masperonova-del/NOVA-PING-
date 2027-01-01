# WireGuard exclusive Android lifecycle

## Implemented in this change

- Register the maintained `GoBackend.VpnService` implementation in the Android manifest.
- Add an in-memory `WireGuardEngine` adapter around `GoBackend.setState()`.
- Parse and validate the transient configuration, single-app allowlist, installed package, and one-peer constraint before stopping HEV; invalid profiles cannot interrupt an existing HEV connection.
- Require Android VPN consent before start.
- Send an explicit HEV stop request with a unique acknowledgement ID and wait for the service to publish its terminal state; a stale SharedPreferences value is never accepted as proof of shutdown.
- Require the acknowledgement to be exactly `stopped`, then reject handoff while Android still reports any active `TRANSPORT_VPN` network.
- Require exactly one included application and reject routing NOVA PING itself. The package is checked for installation, but this adapter does not independently prove that the package is a game; selection must come from a trusted game catalogue/UI.
- Require that the configured application package is installed and that the profile has exactly one peer.
- Keep configuration text (including the private key) in memory only. Do not log or persist it.
- Add unit tests for the exclusive-start and single-app gates.

## Important lifecycle boundary

The WireGuard backend owns its own Android `VpnService` and TUN descriptor. It is not layered over the HEV TUN. The adapter now sends an explicit stop request to `NovaVpnService`, waits up to 12 seconds for a matching terminal acknowledgement, and proceeds only when that acknowledgement is `stopped`. It then checks Android's visible networks and refuses handoff while any `TRANSPORT_VPN` network remains. This avoids treating a stale persisted state as proof that HEV released its TUN. The stop request is performed from a foreground user-initiated flow; it is not a background auto-switch.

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
