# Automatic endpoint observation

## Behavior

- Endpoint observation remains optional and disabled by default.
- When the user enables the opt-in and starts the selected-game VPN tunnel, packet-header metadata is collected automatically for that session.
- No packet payload or application content is read or retained.
- The report's **first observed** and **last observed** timestamps are wall-clock times captured when each admissible endpoint event is recorded.

## Retention and counters

- The detailed in-memory sample ring remains capped at 512 observations.
- Cumulative counters are maintained independently for up to 256 distinct endpoint keys (remote address, remote port, transport).
- Cumulative totals include packet observations, inbound/outbound counts, observed bytes, minimum/maximum/average packet size, and first/last observation times.
- If more than 256 distinct endpoint keys appear in one session, later aggregate updates that cannot be assigned to a new key are counted in `dropped_aggregate_observations`.
- The detailed ring continues to evict its oldest entries at capacity; that eviction does not reduce cumulative counters for endpoints already tracked.

## Interpretation limits

- An observed endpoint is a candidate, not a confirmed COD Mobile match server.
- First/last timestamps show when traffic was observed; they do not identify menu, matchmaking, or match phases.
- This implementation does not calculate RTT, one-way delay, or packet loss to a game server.
- Endpoint addresses and aggregates remain in memory while the tunnel is active and are cleared when the session ends. The persisted session summary contains counts only, not endpoint addresses.

## HEV metadata queue behavior

- Inbound and outbound metadata queues remain independent, bounded SPSC queues; each capacity is 256 records.
- The Android consumer drains at most 512 records per poller cycle in batches of at most 64, then yields for 10 ms after activity or 50 ms when idle.
- Queue overflow increments a telemetry-only counter for the affected direction. It does not reject, delay, or alter the original VPN packet.
- Tunnel diagnostics expose inbound and outbound queue-drop totals separately, plus their sum.
- These counters describe metadata samples that could not be queued. They are not network packet-loss or game-server packet-loss measurements.
- The queue size and drain limits are safeguards, not a guarantee that no telemetry sample will ever be dropped. Device load testing is still required.
