# Radio signal diagnostic prototype — isolated validation

**Branch:** `audit/game-latency-diagnostics-v1`  
**Scope:** isolated prototype only; not connected to the UI, route engine, VPN, or game traffic.  
**Production status:** not integrated; no manifest or permission changes.

## Files

- `RadioSignalReading.kt`: pure data model for generic signal level 0–4 and availability state.
- `RadioSignalCollector.kt`: opt-in collector that checks `FEATURE_TELEPHONY_RADIO_ACCESS`, reads the modem's cached generic level where supported, and registers `TelephonyCallback.SignalStrengthsListener` on API 31+.
- `RadioSignalReadingTest.kt`: unit tests for fresh, stale, unknown-age, unavailable, invalid-range, future-timestamp, and invalid-age cases.

## Privacy boundary

The prototype does not request or collect:
- `ACCESS_FINE_LOCATION` or `ACCESS_COARSE_LOCATION`;
- cell identity, cell location, carrier identity, SIM/subscriber identifiers, or phone number;
- packet contents, CODM data, or game server addresses.

The manifest remains unchanged. No runtime permission prompt is added. If Android or the OEM denies access, the collector reports `PermissionDenied` / `UNAVAILABLE`; it must not request broader permissions automatically.

## Data semantics

- A cached `getSignalStrength()` value is labelled `AGE_UNKNOWN`, because Android does not expose the age of that cached sample.
- A callback sample is timestamped with `SystemClock.elapsedRealtime()` when received.
- Signal level is restricted to Android's generic 0–4 level. It is not RSRP, RSRQ, SINR, throughput, or game latency.
- Missing data remains missing; it is never replaced with a guessed value.
- The listener is unregistered and its executor shut down by `close()`.

## Known limits / required validation

1. The callback API is available from API 31; older supported Android versions can only attempt the cached snapshot (API 28+).
2. Android documentation notes that access to some telephony information is permission-protected. Registration may fail on a device or firmware; the prototype catches security failures and does not request permissions.
3. No test has yet run on the TECNO CK6. OEM behavior, callback delivery, and actual data availability remain unverified.
4. No Android build or CI result is claimed by this document. The branch's workflow run lookup returned no run for the prototype commit.
5. Unit tests exist in source but are not yet confirmed as executed.

## Acceptance gates

- Compile and run `testDebugUnitTest` in CI.
- Verify the collector starts and closes cleanly on Android 14 / TECNO CK6.
- Confirm whether the cached value is available and whether callback registration is accepted without additional permissions.
- Confirm no permission prompt, no network changes, no VPN interaction, and no CODM interruption.
- Only after these gates, consider a separate UI integration proposal.

**Decision:** keep this prototype isolated. Do not merge or integrate it until CI and on-device validation are complete.
