# GNI Milestone B — Tunnel Data-Path Evidence

## Scope

Milestone B adds process-local, privacy-preserving counters at the SOCKS5 relay transfer boundaries. It does not change Android per-app VPN routing, the selected game package allowlist, HEV configuration, or socket protection policy.

## TCP evidence

- CONNECT attempts, successful connects, and failed connects are counted separately.
- Bytes are counted only after the destination stream's write and flush complete.
- Client-to-upstream and upstream-to-client byte totals remain separate.
- Unexpected copy exceptions and confirmed output half-closes are counted separately. Normal socket shutdown/cancellation is not counted as a copy error; a half-close increments only after shutdownOutput() returns successfully.
- A half-close is a relay stream lifecycle event, not proof that the peer application consumed the bytes.

## UDP evidence

- A client datagram is counted as admitted only after SOCKS5 frame parsing, destination resolution, port validation, non-empty payload validation, and the per-association destination-capacity check. A parsed datagram rejected by the destination cap is not counted as admitted.
- An upstream send is counted successful only after DatagramSocket.send returns; failures are separate.
- An upstream response is counted only after its source matches a destination previously admitted by the association.
- Forwarding to the local SOCKS5 client is counted separately from upstream receipt.

## Privacy and interpretation

The new counters retain no remote IP address, remote port, DNS name, five-tuple, or packet payload. They are cumulative in-process counters and are not persisted across process restarts. They are not currently reset per VPN session.

The Android service also polls the four native HEV TUN boundary counters once per second and writes a GNI event only when an interval delta changes. The event contains cumulative values and interval deltas, but no endpoint or packet identity. A session baseline is captured when metadata polling starts; if native counters reset, the current value is treated as the new interval contribution.

These counters prove only that a particular relay operation reached its instrumented software boundary. In particular:
- UDP send success does not prove remote receipt.
- UDP upstream receipt does not prove delivery to the game process until the local forward succeeds.
- TCP bytes copied after local write do not prove remote application consumption.
- Aggregate counters do not correlate a specific request with a specific response.
- None of these counters identifies a CODM match server or measures in-match RTT.

## Explicitly not changed

- No edits to addAllowedApplication or VpnRoutingPolicy.
- No change to upstream socket protection/bypass behavior.
- No payload capture or decryption.
- No endpoint address/port added to the new metrics.
- No claim that HTTP/TCP checkpoints equal game-server ping.

## Validation still required

Run Android unit tests, native metadata tests, lint, and the CI build. CI also verifies that both JNI and C transfer-metrics symbols are exported by each Android ABI. Then inspect the generated APK and perform a controlled TECNO CK6 test. CI success alone does not establish real-device tunnel behavior or CODM match-server identity.

## Native HEV TUN boundary counters

The native HEV patch adds four process-local atomic counters:

- Successful TUN reads: incremented only when `hev_tunnel_read()` returns a non-null packet.
- Successful TUN writes: incremented only when `hev_tunnel_write()` returns a positive byte count.
- TUN writes temporarily blocked: incremented for `EAGAIN` / `EWOULDBLOCK` at the write boundary.
- TUN write errors: incremented for non-retryable write failures, including buffer/memory pressure and other interface errors.

The JNI snapshot exposes these four cumulative counters. They are not per-session, are not packet-correlated with SOCKS5 relay counters, and do not prove that an application or remote server consumed a packet. A successful TUN write means only that the local TUN write call returned a positive byte count. A successful TUN read means only that the local read call returned a packet.

Metadata queue drops remain separate counters and are not classified as transfer failures. These counters reset with the native process/library lifecycle; they are not persisted.
