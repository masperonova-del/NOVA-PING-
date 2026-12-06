# NOVA RTT ENGINE — Design v1

## Objective

Introduce a measurement engine that reports real, repeatable network round-trip measurements without presenting HTTPS transaction time or TCP connection setup time as game-server ping.

The engine is initially a measurement subsystem. It must not change Android routing, inject traffic into CODM, scan arbitrary hosts, or infer server ownership from packet metadata.

## Existing components audited

- `PingMetrics.kt`: already computes median, observed P95, adjacent-sample variation, and loss counts from ordered attempts. Reuse its statistical contract where appropriate; do not create a competing definition.
- `RouteProbe.kt`: already measures DNS, TCP connect, TLS handshake, and HTTP status-line phases against HTTPS control endpoints. Its `tcpConnectMs` is a TCP connection-establishment duration, not ICMP RTT and not game RTT.
- `RouteComparisonEngine.kt`: already compares paired HTTPS control batches and explicitly disclaims game-ping inference.
- `GameEndpointObservationSession.kt` and `GameSessionEvidenceEngine.kt`: provide manually marked lobby/match correlation from opted-in header metadata. They do not contain request/response timestamps and cannot calculate RTT.
- `NovaVpnService.kt`: owns the per-game tunnel and existing socket-protection / network-binding lifecycle. Any future active probe must preserve the established socket-protection and selected-Android-Network rules.

## Measurement taxonomy (mandatory)

Every sample and displayed result must carry a measurement kind:

1. **ICMP_ECHO_RTT** — elapsed time from an ICMP Echo Request to its matching Echo Reply. Only report when the platform and destination actually provide ICMP echo replies. No TCP fallback may be silently labeled ICMP.
2. **UDP_ECHO_RTT** — elapsed time for a documented echo request/response protocol with a matching nonce and response validation. A UDP send without a valid response is not an RTT sample.
3. **TCP_CONNECT_TIME** — time to establish a fresh TCP connection. This is useful connection-establishment telemetry, but it is not a pure ICMP RTT.
4. **HTTPS_TRANSACTION_TIME** — existing DNS/TCP/TLS/HTTP timings. Keep it in the existing HTTPS category.
5. **CODM_REPORTED_MATCH_PING** — value explicitly reported by CODM and captured with a user-authorized, verifiable source. It must remain separate from NOVA's external probes.
6. **CODM_ENDPOINT_RTT** — unavailable unless a documented, permitted game protocol exchange or trusted telemetry exposes a matching request/response. Passive one-way HEV metadata is insufficient.

## Proposed architecture

- `RttProbeRequest`: destination, measurement kind, timeout, sample count, and optional explicit Android `Network`.
- `RttProbeAttempt`: sequence number, monotonic start/end timestamps, elapsed nanoseconds, success/failure category, and measurement kind. Do not store payloads.
- `RttProbeResult`: target label, measurement kind, transport/network provenance, ordered attempts, sample count, timeout count, and derived metrics.
- `RttStatistics`: reuse or extend the existing `PingMetrics` contract for median, observed P95, jitter/variation, and loss. Preserve failed attempts in the original ordered sequence; never drop them before computing loss.
- `RttProbeRunner`: bounded, cancellable execution on a worker thread; no UI-thread networking; no unbounded retries.
- `RttResultRepository`: session-scoped history with explicit target and network fingerprints. Do not persist raw packet payloads or infer a CODM endpoint from public port ranges.

## Probe strategy and implementation order

### Stage A — measurement contract and deterministic tests
- Define typed probe kinds and failure states.
- Use `SystemClock.elapsedRealtimeNanos()` for durations; wall-clock timestamps are metadata only.
- Enforce positive timeout, bounded sample count, monotonic elapsed values, and a maximum concurrency of one probe batch per target/network.
- Test median, P95, jitter, timeout/loss accounting, all-failed batches, cancellation, and invalid samples.

### Stage B — supported reference probes
- Reuse the existing `Network` selection and socket provenance logic.
- `AndroidIcmpSocketCapabilityProbe` remains a no-packet capability check.
- `AndroidIcmpEchoProbe` now sends a bounded five-attempt IPv4 Echo batch to the configured Cloudflare reference address `1.1.1.1`, through a ping datagram socket bound to one validated physical Android Network.
- Each reply is accepted only when the connected peer matches and ICMP type/code, kernel-assigned identifier, sequence, and per-attempt nonce match. Durations use `SystemClock.elapsedRealtimeNanos()`.
- The result is strictly `ICMP_ECHO_RTT` to a public reference host. It is not a CODM match-server RTT and must never be displayed as such. Unsupported socket access, timeouts, and mismatches remain explicit failures.
- If ICMP is unavailable, show **ICMP indisponible**. Do not fabricate a ping number.
- Keep TCP connect timing as a separately labeled fallback/diagnostic metric; never relabel it as ICMP.
- UDP echo is allowed only against a documented echo service or a user-controlled endpoint that explicitly supports a nonce-based echo contract.

### Stage C — CODM correlation
- Join probe batches to the already explicit lobby/match phase markers for context only.
- Do not send arbitrary probes to observed CODM IP addresses or ports.
- Do not inject packets into the game flow or replay game packets.
- A passive endpoint candidate is not a server identity and does not provide RTT.
- Show CODM's own in-game ping separately when the user supplies or authorizes a verifiable reading source.

### Stage D — decision and history
- Report median, P95, min/max, jitter, successful/failed attempts, loss percentage, target, probe kind, network, and confidence/sample count.
- Persist each cross-check as a bounded session record (maximum 30) containing timestamp, transport label, Android Network handle for provenance, ICMP target and measurement kind, ICMP aggregate metrics, endpoint labels, HTTPS phase timings/status/failure, and verdict. Do not persist raw IPs or payloads.
- Expose a dedicated history view with the latest ten sessions and the latest compatible pair comparison.
- Compare only sessions with the same transport label, exact Android Network handle, ICMP target and measurement kind, ICMP attempt count, and ordered HTTPS endpoint set. A reconnect or network switch creates a new comparison series rather than assuming that two Wi-Fi or two cellular connections are identical.
- Display deltas as newer minus older; positive latency deltas mean the newer session took longer. Missing measurements remain unavailable rather than becoming zero.
- Never recommend a route based only on one sample or on HTTPS transaction time.
- Mark results inconclusive when samples are too few, target behavior is unstable, or the probe is blocked/rate-limited.

## Safety, privacy, and routing invariants

- No payload capture or storage.
- No arbitrary endpoint scanning, port enumeration, or game packet injection.
- Probe only configured reference destinations or documented echo services.
- Explicit user start/stop; bounded sample counts and timeouts.
- Preserve VPN socket protection and `Network.bindSocket()` provenance. Prevent a probe from being captured by NOVA's own tunnel unintentionally.
- A probe must never silently switch between VPN, Wi-Fi, and mobile data during a batch.
- Store aggregate results by default; avoid retaining raw endpoint IP addresses unless essential and explicitly disclosed.

## Acceptance criteria

1. Every result declares its exact measurement kind.
2. A TCP connect duration can never be rendered as ICMP RTT or CODM ping.
3. Every attempt uses monotonic elapsed time.
4. Failed/time-out attempts remain in the denominator for loss accounting.
5. Median, P95, jitter, and loss are deterministic under unit tests.
6. A blocked or unsupported probe produces an explicit unavailable state, not a guessed value.
7. The selected Android Network is validated before a measurement batch is accepted; the ICMP socket capability check is explicitly not an RTT measurement.
8. CODM endpoint RTT remains unavailable until a valid permitted request/response or trusted game telemetry exists.
9. Existing HTTPS route comparison behavior remains unchanged.
10. Cross-check sessions are saved locally with a 30-session cap; history comparison rejects mismatched transport or probe plans.
11. No change is made to `main`; this work remains in a draft PR until CI and review pass.

## First implementation milestone

Implement the typed measurement contract, statistics tests, and a safe reference-probe adapter after confirming the Android runtime support path. The initial UI must distinguish:
- Ping ICMP (when truly available)
- Connexion TCP
- Contrôle HTTPS
- Ping affiché par CODM (external/user-reported)

No APK is required for this design milestone.


## CODM match-window correlation milestone

`CodmMatchEvidenceCorrelator` associates the closest compatible public-reference snapshot before an explicitly marked match start and after an explicitly marked match end.

- Each snapshot must be within a bounded 15-minute window of its match boundary by default.
- Both snapshots must match the exact transport label and Android Network handle recorded for the match window.
- The existing history comparator must also accept the pair: same ICMP target/type/sample count and same ordered HTTPS controls.
- Missing, stale, network-mismatched, or incompatible snapshots produce explicit statuses; no delta is fabricated.
- A successful result is labelled `CORRELATED_REFERENCE_EVIDENCE_ONLY` and explicitly states that it is not CODM server RTT and does not establish causation.
- This pure correlation model has unit tests. The user-facing manual marker/history integration is documented in the following section; automatic in-game ping extraction remains out of scope and device validation is still required.


## CODM match-window UI integration

- The VPN observation session now records explicit match start/end timestamps from the user-operated phase markers.
- It stores the exact Android underlay Network label and handle selected for the tunnel, not the VPN transport label.
- The session summary broadcasts and persists the match-window ID, marker times, and underlay identity.
- The app stores up to 30 completed match windows locally and exposes **HISTORIQUE DES PREUVES DE MATCH CODM**.
- Each window is correlated against public ICMP + HTTPS snapshots only when snapshots exist within 15 minutes of the match boundaries and the exact underlay identity and reference parameters are compatible.
- Missing or incompatible evidence is reported as such; the UI explicitly says these public references are not CODM server RTT and do not establish causation.
- This remains a manual marker workflow. It does not infer match boundaries or inspect game payloads.


## Multi-game core generalization milestone

- `GameCatalog` now maps known Android package names to stable game IDs for CODM, PUBG Mobile, Free Fire, and Mobile Legends; unknown packages remain `other`.
- The endpoint-observation session now receives its game ID from this central package resolver instead of a CODM-versus-other conditional.
- `GameSessionEvidenceCorrelator` provides the shared before/after public-reference correlation contract for any game ID.
- The existing `CodmMatchEvidenceCorrelator` remains as a compatibility facade for the current CODM history UI and delegates to the generic engine.
- This does not verify game-server addresses or convert public-target RTT into game-server RTT. Game-specific endpoint evidence remains unverified until supported by reliable sources and device measurements.
- The next milestone is to replace CODM-only UI persistence and labels with generic game-session history, while preserving existing stored CODM records during migration.
