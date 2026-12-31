# Radio Intelligence — integration contract (design only)

**Branch:** `design/radio-intelligence-integration-v1`  
**Base:** `audit/game-latency-diagnostics-v1` at `f35e3af76a6e7da75f26cf1b01f52cc93860096e`  
**Status:** design-only; no production integration.

## Objective

Define a safe, evidence-labelled way to present Wi-Fi and cellular radio observations alongside NOVA PING network diagnostics. Radio indicators must never be presented as measured Internet latency or in-game ping.

## Existing building blocks

- Wi-Fi: `WifiRadioIntelligence` provides RSSI-derived quality bands, frequency band, and negotiated link speed. Its documentation states that these are local radio indicators, not CODM ping or measured Internet throughput.
- Cellular: `RadioSignalReading` and `RadioSignalCollector` provide Android's generic signal level (0–4), availability states, a cached snapshot where supported, and an API 31+ callback path.
- Cellular callback timestamps represent callback receipt time, not a guaranteed modem measurement timestamp. Cached readings have unknown age.
- The cellular prototype has not been physically validated on the TECNO CK6. Permission and OEM behavior remain unverified.

## Proposed domain contract

A future integration should normalize both collectors into an immutable observation with:

- `transport`: WIFI or CELLULAR;
- `quality`: transport-specific display category, never a shared numeric score;
- `availability`: AVAILABLE, AGE_UNKNOWN, STALE, UNAVAILABLE, INVALID, or PERMISSION_DENIED where applicable;
- `observedAtElapsedRealtime`: only when the source provides a defensible local receipt timestamp;
- `sourceSemantics`: explicit label such as WIFI_RSSI, WIFI_NEGOTIATED_LINK_SPEED, CELLULAR_GENERIC_LEVEL;
- `limitations`: human-readable explanation of what the value does not measure.

Do not average Wi-Fi RSSI and cellular level. Do not convert either into milliseconds. Do not infer game-server RTT, packet loss, congestion, ISP routing quality, or expected FPS from radio readings.

## UI integration proposal (not implemented)

1. Keep the existing Wi-Fi section and its current wording.
2. Add a cellular section only when the active transport is cellular and a reading is actually available.
3. Display unavailable or permission-denied states honestly; do not prompt for location, phone-state, or other broader permissions as a fallback.
4. Label cached cellular data as age unknown. Label callback data as callback received, not modem sample time.
5. Keep radio diagnostics visually separate from measured network checkpoints and any future verified game-traffic measurement.
6. Never imply that a better radio indicator guarantees a lower game ping.

## Privacy and platform boundaries

- No cell IDs, cell location, carrier identity, SIM/subscriber identifiers, phone number, or precise location.
- No packet payload inspection or CODM traffic interception.
- No new Android permissions in this design phase.
- No DNS, routing, VPN, proxy, socket-protection, or network preference changes.
- Collect only while an explicitly scoped diagnostic session is active; always unregister listeners and release executors on close.
- A permission or OEM failure must degrade to an unavailable state, not trigger a permission escalation.

## Required gates before implementation

### Gate A — source and CI
- Compile and run unit tests for both Wi-Fi and cellular models.
- Add tests for transport switching, missing readings, stale/unknown-age data, and ensuring radio values cannot enter latency fields.
- Verify no manifest permission changes and no production network/VPN behavior changes.

### Gate B — TECNO CK6 / Android 14
- Confirm cellular cached-value availability.
- Confirm callback registration and delivery behavior without adding permissions.
- Confirm clean start/stop and listener cleanup.
- Confirm no permission prompt, connectivity interruption, or CODM interruption.
- Record unavailable results as valid outcomes; do not fabricate readings.

### Gate C — product acceptance
- Review all labels and empty states for semantic accuracy.
- Confirm Wi-Fi and cellular sections do not imply measured game ping.
- Only then create a separate implementation PR for review. This design branch itself must not be merged as production code.

## Explicit non-goals

- No RSRP, RSRQ, SINR, cell identity, or cell-location collection.
- No continuous background polling.
- No game-specific ping estimation from signal strength.
- No automatic network switching or optimization based solely on radio quality.
- No production UI, manifest, routing, or VPN modifications in this branch.

**Decision:** retain this as a design contract. Physical-device validation is still required before implementation.
