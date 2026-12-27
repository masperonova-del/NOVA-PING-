# NOVA PING — Game Network Intelligence V2

**Status:** Architecture proposal (RFC), not an implementation  
**Baseline:** PR #100 head `4e24af8a831eb914a4751f607b768e24e0451870`  
**Scope:** Integrate existing Android network monitoring, HEV endpoint metadata, game phase markers, measurement engines and route decisions into one evidence-driven model.  
**Non-goals:** Rebuild either monitor, inspect packet payloads, reverse-engineer private game protocols, inject probes into live match servers, or claim game-server RTT without a valid measurement source.

---

## 1. Executive decision

NOVA PING already has two complementary observation paths:

1. **Device/network state:** `NetworkMonitorService` observes Android connectivity state, transport availability, validation and default-network changes.
2. **Game-flow metadata:** `NovaVpnService` and the HEV metadata hook observe endpoint-level metadata while the selected game's traffic is traversing the NOVA VPN path and observation is enabled.

The next architectural step is **not another monitor**. It is a shared correlation and evidence layer that can interpret these existing sources on one timeline and make conservative, explainable decisions.

The proposed central capability is named **Game Network Intelligence (GNI)**. It is a domain engine, not a new VPN service and not a replacement for HEV.

### Product outcome

For each observation session, GNI should answer:

- What network was the device using at each point in time?
- Which game-related endpoints were active, and what evidence supports that association?
- Which flows persisted, appeared, disappeared or changed around a game phase or network transition?
- Which measurements are actual RTT measurements, and which are only diagnostic proxies?
- Is there enough comparable evidence to evaluate a direct path against a candidate route?
- What can NOVA BOOST safely recommend, and what must remain unknown?

The engine must prefer **unknown** over an unsupported conclusion.

---

## 2. Current baseline and constraints

### Existing components to reuse

| Existing component | Responsibility retained in V2 | Boundary |
|---|---|---|
| `NetworkMonitorService` | Android transport/default-network/connectivity observations | OS state, not packet-level diagnosis or game ping |
| `NetworkContext` / network presence and stability components | Current network context and existing stability signals | Do not duplicate their state machines |
| `NovaVpnService` | VPN lifecycle, selected-game observation session and report publication | Remains the owner of the VPN/tunnel lifecycle |
| HEV native metadata hook | Metadata-only endpoint observations | No payload inspection; only traffic visible through this capture path |
| `GameEndpointObservationSession` | Bounded endpoint aggregates and manual/automatic-suggestion markers | Suggestions are not ground truth |
| `RouteComparisonEngine` and `RouteProbe` | Existing DNS/TCP/TLS/HTTPS diagnostic comparisons | Public HTTPS checkpoints are not game-server RTT |
| `DecisionEngine` / `NovaBoostEngine` | Existing explainable recommendations and gates | Must not upgrade proxy measurements into game evidence |
| WireGuard client and relay UI | Existing manually configured tunnel capability | A local UP state alone is not proof of a healthy remote relay or better game route |

### Known limitations that V2 must preserve explicitly

- The network monitor's periodic snapshots are nominal, not exact; Android may defer them during sleep.
- The monitor's displayed history is bounded. It is not a complete event ledger for a long session.
- HEV endpoint metadata exists only while the relevant VPN/observation path is active and can only describe traffic visible to that path.
- The detailed metadata ring is bounded. Aggregate counters are separate, but native queue drops and aggregate-capacity limits must remain visible.
- Manual game phase markers are the strongest current source of phase ground truth. UDP endpoint changes are suggestions, not match-start detection.
- Android may change the active network while the game is running. Existing sockets may fail and require the game to reconnect; the engine must not label this automatically as a server migration.
- The current public HTTPS checks measure diagnostic destinations, not CODM match servers.
- No authoritative CODM match-server identity or game-protocol RTT measurement has been established by the supplied observations.

---

## 3. Target architecture

The central engine consumes normalized events from adapters around existing sources. It does not own or restart those sources.

```text
Android ConnectivityManager
        |
        v
NetworkMonitorService ---- Network-state adapter ---------+
                                                           |
NovaVpnService + HEV metadata hook                         |
        |                                                  v
        +---- Endpoint/session adapter ------------> GNI Event Ingress
                                                           |
Manual phase markers --------------------------------------+
                                                           |
Route/diagnostic measurement results ----------------------+
                                                           v
                                               Normalized Session Timeline
                                                           |
                                      +--------------------+------------------+
                                      |                    |                  |
                                      v                    v                  v
                              Flow Correlator       Network Transition   Evidence Registry
                                      |               Correlator              |
                                      +--------------------+------------------+
                                                           |
                                                           v
                                                Evidence / Confidence Model
                                                           |
                                      +--------------------+------------------+
                                      |                    |                  |
                                      v                    v                  v
                              Session Report        Measurement Planner   Decision Engine
                                                           |                  |
                                                           v                  v
                                                   Route Comparison      NOVA BOOST Gate
```

### Architectural rule

**One event timeline, multiple independent state dimensions.**

Game phase and network connectivity must not be represented as one state machine. A match can continue while the transport changes; a network can be stable while the game returns to the lobby. The model therefore keeps at least:

- `gamePhase`: user-confirmed phase markers and an explicitly unknown interval between them;
- `networkState`: Android-observed transport, validation and default-network changes;
- `tunnelState`: VPN/HEV lifecycle and readiness;
- `flowState`: observed endpoint activity and lifecycle;
- `measurementState`: the method and validity of each active measurement.

A transition in one dimension must not silently mutate another.

---

## 4. Normalized event contract

Every source adapter should publish immutable events through one internal interface. The first implementation must inspect the existing service communication and persistence mechanisms before choosing the concrete transport (in-process interface, explicit app-internal message, or local repository). Do not add a second monitor or a heavyweight storage dependency before that audit.

### Required event envelope

| Field | Meaning |
|---|---|
| `eventId` | Unique event identifier |
| `sessionId` | Observation/session identifier |
| `source` | `NETWORK_MONITOR`, `HEV_METADATA`, `GAME_MARKER`, `TUNNEL_LIFECYCLE`, or `MEASUREMENT` |
| `type` | Typed event name |
| `elapsedRealtimeNanos` | Monotonic timestamp for ordering and durations |
| `wallClockEpochMs` | Display/export timestamp |
| `networkGeneration` | Local generation incremented when the observed default network changes |
| `payloadVersion` | Schema version for forward-compatible persistence |
| `payload` | Typed, source-specific metadata |

Use monotonic time for correlation and durations. Wall-clock time is for display only; clock adjustments must not reorder events.

### Event families

**Network events**
- default network available/lost/changed;
- transport changed (Wi-Fi, cellular, VPN, other);
- Internet validation changed;
- network capabilities changed;
- signal/link properties changed, only when already available from the OS.

**Flow events**
- endpoint first seen;
- endpoint aggregate updated;
- endpoint last seen/expired;
- metadata queue drop or aggregate saturation counter updated.

**Game phase events**
- manual lobby;
- manual match start;
- manual match end;
- manual return to lobby;
- automatic traffic-transition suggestion.

Automatic suggestions must retain their source label and must never be promoted to manual truth.

**Tunnel events**
- permission granted/revoked;
- tunnel start requested;
- TUN established;
- HEV ready/stopped/failed;
- SOCKS bridge ready/closed;
- tunnel underlay/network generation changed.

**Measurement events**
- measurement started/completed/failed;
- method, protocol and destination class;
- sent/received counts where meaningful;
- raw sample reference or privacy-safe summary;
- explicit validity and limitation labels.

### Network identity and privacy

- Do not store raw Wi-Fi passwords, credentials, packet payloads or account identifiers.
- Avoid persisting SSIDs/BSSIDs by default. Use an ephemeral network-generation ID and, only if continuity across a session is necessary, a locally salted non-reversible fingerprint with a documented reset policy.
- Remote endpoint IP/port metadata remains opt-in and local by default, with bounded retention and a clear export action.
- Do not transmit endpoint inventories to a server without a separate, explicit consent flow.

---

## 5. Correlation model

GNI performs correlation; it does not manufacture ground truth.

### 5.1 Flow identity

A flow key is based on the available metadata:

`protocol + remoteAddress + remotePort + direction`

If local endpoint information is unavailable, the model must not invent it. A flow may be observed in both directions; the aggregate should preserve inbound and outbound counts separately.

### 5.2 Lifecycle

An endpoint can be classified as:

- `NEW`: first observed in the current session or network generation;
- `ACTIVE`: recent metadata continues to arrive;
- `QUIET`: no recent event, but the flow has not been declared ended;
- `ENDED`: an explicit close signal exists, otherwise only an inactivity expiry may be reported;
- `REAPPEARED`: a previously observed key becomes active again;
- `NETWORK_DISCONTINUITY`: activity was interrupted around a confirmed network-generation change.

Do not call an inactivity timeout a TCP/UDP close. Report it as inactivity/expiry.

### 5.3 Orthogonal phase and network correlation

For each flow interval, attach the overlapping manual phase interval and network generation. Preserve boundary uncertainty:

- if a flow begins before a manual marker, report the exact offset;
- if a flow ends before a marker, report the gap;
- if network transition overlaps the gap, annotate the correlation;
- if marker taps are duplicated, preserve the raw events and derive a debounced *view* without deleting evidence.

The raw event stream must remain immutable. Debouncing is a presentation/derived-analytics rule, never destructive data rewriting.

### 5.4 Network transition handling

When Android reports a default-network transition:

1. increment `networkGeneration`;
2. record old/new transport and validation state;
3. create a transition interval with observed start/end timestamps;
4. annotate flows that stop or reappear around the interval;
5. mark the continuity of a flow as uncertain across generations unless independently demonstrated;
6. do not infer a CODM server change from the IP/port change alone.

The engine should distinguish an actual Android default-network change from Wi-Fi merely becoming available in the background.

---

## 6. Evidence and confidence model

Evidence is stored as facts with provenance, not as one unexplained score.

### Evidence dimensions

- **Phase alignment:** overlap with manually marked game intervals.
- **Repeatability:** recurrence across independent matches and sessions.
- **Bidirectionality:** observed inbound and outbound activity.
- **Traffic profile:** packet counts, size distribution and cadence, without payload inspection.
- **Network continuity:** whether the flow spans a stable network generation or a confirmed transition.
- **Game association:** whether observation was scoped to the selected game package and active game session.
- **Authoritative corroboration:** documented vendor/platform data or another independently verified source.

### Output classes

| Classification | Meaning |
|---|---|
| `UNKNOWN` | Insufficient or contradictory evidence |
| `OBSERVED_ENDPOINT` | Endpoint metadata exists, role unknown |
| `GAME_CORRELATED_CANDIDATE` | Repeated or strong temporal association with manually marked game phases |
| `AUXILIARY_CANDIDATE` | Activity is present but appears outside or across multiple phases |
| `AUTHORITATIVELY_VERIFIED` | Supported by an authoritative source, with provenance recorded |

The supplied session reports support `GAME_CORRELATED_CANDIDATE` for several UDP flows. They do not support `AUTHORITATIVELY_VERIFIED`.

Do not use hard-coded confidence percentages until a labeled validation dataset exists. Initially expose evidence reasons and a qualitative confidence band. Any numeric score introduced later must be calibrated against independently labeled sessions and tested for false positives.

---

## 7. Latency measurement: strict measurement contract

This is the most important technical gate.

### Measurement classes must remain separate

1. **Game-reported RTT:** value provided by the game/platform through a documented, permitted interface or captured by a clearly disclosed manual observation workflow.
2. **Cooperative endpoint RTT:** active request/response measurement to an endpoint designed to respond to the probe. This measures that endpoint/path, not automatically the game server.
3. **TCP connect time:** time to establish a TCP connection to a service.
4. **DNS resolution time:** resolver timing.
5. **TLS handshake time:** TLS negotiation timing.
6. **HTTPS response timing:** request/response timing to the public control endpoint.
7. **Passive flow metadata:** packet timing/counters without a validated request-response pairing; this is not RTT.

No UI, report, API or recommendation may label classes 2–7 as “CODM ping”.

### Safe measurement strategy

- First investigate whether CODM or its platform exposes a documented telemetry interface or an in-game displayed RTT that can be recorded with explicit user consent.
- If a cooperative NOVA measurement endpoint is built, define a documented nonce-based request/response protocol and report its destination and measurement class.
- Do not inject arbitrary UDP probes, crafted payloads or diagnostic traffic into live match-server endpoints. Passive observation does not authorize active probing.
- If no authoritative game RTT source exists, say so plainly and present only separately labeled network diagnostics and game-correlated flow evidence.

### Validity requirements

Every latency result includes:
- protocol and exact measurement method;
- destination class and identity;
- sample count and failures;
- monotonic timing source;
- timeout and retry policy;
- median, observed P95 and variation only when sample counts support them;
- network generation and tunnel state;
- confidence and known limitations.

A measurement is not comparable if destination, method, transport, device or network conditions differ materially.

---

## 8. Route Engine and NOVA BOOST integration

GNI provides evidence; it does not directly change routing.

### Route candidate evaluation

A route candidate must have:
- a real, configured remote endpoint;
- verified tunnel handshake/health, not merely local interface state;
- explicit traffic-routing scope;
- a clear baseline and candidate measurement plan;
- comparable conditions and repeated trials;
- a tested fallback to direct connectivity.

### Decision gates

NOVA BOOST must remain **OFF / NO BENEFIT PROVEN** unless all required gates pass:

1. user has explicitly enabled the route;
2. the remote relay is reachable and authenticated;
3. the intended traffic is confirmed to use that route;
4. no DNS, leak or routing-policy regression is detected;
5. measurements are comparable and repeated;
6. the evidence shows a meaningful benefit for the metric actually measured;
7. rollback to direct connectivity is available and tested.

An improvement to a public HTTPS checkpoint can justify a diagnostic-path statement only. It cannot alone authorize a claim of improved CODM ping.

### A/B evaluation

For each candidate, compare direct and candidate paths with:
- same device and game build;
- same physical access network and network generation;
- same game mode/region when available;
- same measurement class and destination;
- repeated, preferably interleaved trials to reduce time-of-day/load bias;
- separate reporting for game-reported RTT and public diagnostic endpoints.

If game-reported RTT is unavailable, the result must explicitly say that in-game benefit remains unverified.

---

## 9. Session persistence, lifecycle and bounded data

GNI should persist a compact, append-only session timeline locally, while preserving existing bounded endpoint aggregates.

Recommended retention layers:

- **Raw event timeline:** bounded by session duration and a documented maximum event count/size.
- **Endpoint aggregates:** retain current capacity controls and saturation/drop counters.
- **Derived correlations:** recomputable from the raw event timeline; never the only copy of a critical fact.
- **Session summary:** phase intervals, network generations, endpoint evidence, measurement references and data-quality counters.

Do not silently discard events. Every cap must expose:
- configured capacity;
- current occupancy;
- dropped/evicted count;
- reason for drop;
- whether the loss affects raw detail, aggregate totals or derived confidence.

Session recovery after Activity recreation must query the service/repository as source of truth. UI checkbox state is not the source of truth for an active service session. A force-stop, revoked VPN permission or actual service death must be represented as interruption, not falsely restored as an active tunnel.

---

## 10. Failure handling and trust boundaries

| Condition | Required behavior |
|---|---|
| Wi-Fi becomes available but is not the default network | Record availability; do not declare a transport switch |
| Default network changes during a match | Start a new network generation and annotate flow discontinuity |
| HEV metadata stops while Android network remains available | Report capture/tunnel interruption separately from Internet loss |
| Game process changes or is not selected | Do not attribute endpoints to the game |
| Endpoint changes without a network transition | Record endpoint change; do not infer server migration |
| Duplicate manual marker taps | Preserve raw markers; derive a debounced timeline view |
| Native metadata queue drops | Reduce confidence and show the exact drop counter |
| Aggregate capacity saturates | Report untracked endpoints; never imply complete inventory |
| Public HTTPS probe improves | Report only public diagnostic improvement |
| Relay handshake succeeds but game path is unverified | Do not claim gaming optimization |

---

## 11. Delivery plan — large coherent milestones

This is a staged architecture programme, not a queue of cosmetic fixes.

### Milestone A — GNI foundation and unified timeline

Deliver:
- typed event contract and schema version;
- adapters for existing network, HEV, phase-marker and tunnel events;
- monotonic ordering and network-generation model;
- local session repository with bounded retention and visible loss counters;
- replayable tests using synthetic event timelines.

Acceptance:
- a Wi-Fi/mobile transition is correlated with flow disappearance/reappearance;
- a game marker never gets inferred from UDP activity;
- event order remains correct if wall-clock time changes;
- raw evidence remains recoverable after Activity recreation;
- no duplicate network monitor is introduced.

### Milestone B — Game-flow evidence and endpoint intelligence

Deliver:
- flow lifecycle and phase-overlap correlation;
- repeatability across sessions;
- candidate classification with provenance;
- explicit handling of auxiliary/persistent flows and network discontinuities;
- report export showing why each candidate received its classification.

Acceptance:
- known session examples classify as candidates, not verified servers;
- a network transition cannot be mislabeled as a server migration;
- duplicate markers do not distort the derived phase timeline;
- bounded queues/capacities never hide data loss.

### Milestone C — Valid game-latency measurement

Deliver:
- documented assessment of permitted game telemetry sources;
- measurement adapter(s) with explicit protocol and destination class;
- separate game RTT and diagnostic endpoint metrics;
- validation against a known cooperative endpoint or authoritative game reading.

Acceptance:
- no measurement is called game RTT without a valid game-specific source;
- TCP/DNS/TLS/HTTPS and passive metadata remain separately labeled;
- sample count, failures and timing source are visible.

### Milestone D — Evidence-driven route selection and BOOST

Deliver:
- relay health and route-use verification;
- controlled direct/candidate evaluation;
- confidence and benefit gates;
- automatic rollback and no-benefit state;
- device validation on supported Android devices.

Acceptance:
- tunnel UP alone cannot enable a positive optimization verdict;
- no public HTTPS-only result can claim CODM ping improvement;
- route activation and fallback are observable and testable;
- a candidate is recommended only after repeatable, comparable evidence.

---

## 12. Test strategy

### Unit tests
- event ordering with wall-clock jumps;
- network generation transitions;
- flow lifecycle and reappearance;
- phase overlap and marker debounce view;
- confidence provenance;
- capacity saturation and drop accounting;
- measurement-class validation;
- route decision gates and rollback conditions.

### Integration tests
- network monitor adapter to GNI timeline;
- HEV metadata adapter to flow aggregates;
- service recreation and Activity recreation;
- tunnel start/stop and VPN permission revocation;
- transition from Wi-Fi to cellular and back;
- report serialization/deserialization with schema versioning.

### Device validation
On TECNO CK6 / Android 14:
- monitor active while Activity is backgrounded;
- game observation active while tunnel is ready;
- Wi-Fi availability vs actual default-network switch;
- Wi-Fi/mobile transition during a marked match;
- reconnect and subsequent flow appearance;
- process/service interruption;
- battery optimization and deep-sleep behavior.

A CI pass validates code and tests, not these physical-device scenarios.

---

## 13. Explicit non-goals and prohibited shortcuts

- No second network monitor.
- No rewrite of HEV or the VPN service just to centralize events.
- No packet payload capture or decryption.
- No reverse engineering or spoofing of private game protocol messages.
- No arbitrary active probes to live CODM match endpoints.
- No server identity claim from ASN, port range, packet count or geography alone.
- No game-ping claim from public HTTPS checkpoints.
- No automatic route activation based on one favorable sample.
- No direct edits to `main`; all implementation work remains on dedicated branches and PRs.

---

## 14. Pre-implementation audit gates

Before Milestone A code begins, verify these items against the exact branch that will be used:

1. Current PR dependency chain (#97 → #99 → #100) and merge state.
2. Actual process model and service communication paths.
3. Existing persistence contracts and data ownership for both monitors.
4. Timestamp source and precision used by HEV/native metadata.
5. Native queue/drop counters and aggregate saturation semantics.
6. Android network identity behavior across Wi-Fi/cellular/VPN transitions.
7. Existing tests and CI branch filters for the chosen base.
8. Whether a documented, permitted game RTT source exists.

If a capability already exists, adapt it; do not duplicate it. If a required source does not exist, record the limitation before implementation.

---

## 15. Final architecture decision

**Approve the direction:** build a central, evidence-driven Game Network Intelligence layer over the existing observers.

**Do not start with a new monitor or a new tunnel.** Start with the event contract, session timeline and source adapters. Then use the resulting evidence to improve endpoint classification and decide whether a valid game-specific latency measurement is technically available.

The first release of GNI is successful only if it can explain what happened during a session without making unsupported claims. Actual gaming optimization remains a separate acceptance gate and must be proven with comparable in-game evidence.
