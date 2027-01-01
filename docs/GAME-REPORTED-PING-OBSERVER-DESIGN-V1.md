# Game-Reported Ping Observer — Architecture Proposal v1

## Status

Design-only proposal. This document does not implement screen capture, OCR, active probing, routing changes, or endpoint classification. It is based on the current GNI endpoint-observation and timeline contracts and on a provisional 26-sample CODM ping series transcribed from a recording by an external assistant. The original video has not yet been inspected in this work item.

## Objective

Capture the latency value that Call of Duty: Mobile displays to the player and preserve it as a separately sourced observation. The value must never be mislabeled as an independently measured RTT, a socket RTT, or a confirmed server measurement.

Canonical measurement class: `GAME_REPORTED_PING`.

## Existing building blocks confirmed in this branch

- `GameEndpointObservation` stores opt-in, header-only TCP/UDP endpoint metadata and explicitly labels endpoint roles as unconfirmed.
- `GameEndpointObservationSession` stores bounded endpoint samples and phase markers.
- `GameNetworkIntelligenceTimeline` provides a bounded, sequenced event timeline.
- `GniSourceAdapters.measurement()` currently represents generic measurement results; it is not itself a CODM ping reader.
- PR #105 adds native TUN/HEV transfer deltas, which can be correlated as separate evidence, not treated as proof of game-server delivery.

## Proposed components

### 1. User-consented capture controller

- Start only from an explicit user action.
- Use Android MediaProjection with the platform consent flow; no silent capture or automatic restart after consent revocation.
- Show an ongoing foreground notification while capture is active.
- Stop cleanly on user request, projection revocation, service teardown, or app lifecycle failure.
- Do not persist screenshots or video frames. Keep only the minimal cropped pixel buffer needed for OCR in memory and release it promptly.
- Inspect Android 14 media-projection foreground-service declarations and lifecycle requirements before implementation.

### 2. Ping-region OCR

- Initial region hypothesis: top-right HUD area, based on the supplied still image; exact crop, scaling, contrast, and localization remain to be validated against the original recording and device layout.
- Recognize a numeric value followed by the CODM latency unit when present.
- Reject malformed, out-of-range, partially occluded, or low-confidence OCR results.
- Deduplicate repeated frames without fabricating samples.
- Preserve OCR confidence and parser version for auditability.
- Do not assume a fixed screen coordinate across aspect ratios, HUD layouts, display cutouts, or orientation changes.

### 3. Sample contract

Each accepted sample should contain:
- `sessionId`
- `source = GAME_SCREEN_OCR`
- `measurementClass = GAME_REPORTED_PING`
- `valueMs`
- `occurredAtEpochMs`
- `receivedAtElapsedRealtimeMs`
- `ocrConfidence`
- `captureSequence`
- `parserVersion`

Use monotonic elapsed-realtime for interval ordering and wall-clock time only for human-readable reports. Record both capture and receipt times so OCR processing delay is measurable. Do not store raw frames, full screenshots, or unrelated screen text.

### 4. Statistics and quality controls

Compute only from accepted samples:
- count, median, mean, minimum, maximum, P95, range, and sample standard deviation;
- inter-sample interval and missing-sample count;
- OCR rejection count and confidence distribution.

Do not label a short sample window as long-term stability. Do not interpolate missing values. Keep source values immutable; derived statistics must be reproducible from the sample list.

### 5. Correlation with network evidence

Correlate by the same local session and monotonic time window:
- CODM-reported ping samples;
- endpoint observations (TCP/UDP metadata);
- manual phase markers (lobby, match start/end);
- GNI network transitions;
- native TUN/HEV interval counters and SOCKS5 relay counters, where available.

Use a configurable bounded time window and display the actual offset between events. Correlation means temporal coincidence only. It does not prove that a candidate endpoint is the match server or that a TUN counter represents CODM payload delivery.

### 6. Route discovery — separate workstream

Do not implement traceroute or send probes to candidate endpoints as part of this OCR phase. First perform an Android/NDK feasibility audit for available socket permissions, TTL/hop-limit control, ICMP response handling, network binding, and impact on the selected game's traffic. Any future route report must distinguish responding hops, timeouts, and probe-path uncertainty. A probe route is not automatically the game's packet route.

## Privacy and safety invariants

- Explicit, revocable MediaProjection consent.
- No background or covert screen capture.
- No screenshot/video retention and no external upload of captured screen content.
- Endpoint collection remains opt-in and limited to the selected game package.
- No packet payload capture.
- No automatic traffic rerouting or VPN policy changes.
- No endpoint is labeled as a confirmed match server without independent evidence.
- No claim of ping improvement based solely on correlation.

## Provisional reference dataset (not yet independently verified)

A 26-point transcription supplied by the user from a recording, with approximate timestamps spanning 0–48 seconds:
- mean: 87.7 ms;
- median: 85 ms;
- minimum: 75 ms;
- maximum: 125 ms;
- three values exceed 100 ms (108, 125, 109 ms).

This dataset is a test fixture candidate only. It must be checked against the original recording before being used as an OCR acceptance benchmark. The reported end-of-match score and penalty are contextual notes, not evidence that ping variation caused a disconnect or penalty.

## Implementation gates

1. Inspect the original recording and validate HUD region and sample timing.
2. Audit Android 14 MediaProjection and foreground-service integration in the actual app manifest/service architecture.
3. Define unit tests for parser correctness, invalid frames, duplicate samples, timestamp ordering, consent revocation, and bounded memory.
4. Implement on a dedicated feature branch with no changes to `main` or unrelated PRs.
5. Run CI, then validate on the TECNO CK6 with explicit user consent.
6. Only after OCR validation, implement GNI correlation and a report view.
7. Handle route discovery in a separate design and feasibility review.

## Non-goals

- Reconstructing the exact CODM server route from a screen recording.
- Treating OCR ping as independent network RTT.
- Inferring match-server identity from recurrence, packet size, or temporal correlation alone.
- Changing VPN routing, DNS, or game traffic paths.
