# CODM Ping Video Reference — Calibration Notes v1

## Status

Reference-video inspection completed. This document records visual observations and calibration hypotheses only. It does not claim measured OCR accuracy or implement screen capture.

## Source media

- Container: MP4
- Duration: 252.26 seconds
- Frame size: 1600 × 720
- Nominal frame rate reported by the media: approximately 21.331 FPS
- Frame count reported by the media: 5,381

The video is used locally for visual inspection. It is not added to the repository and no full-frame recording is retained by the proposed app feature.

## HUD observations

The user-provided coordinate analysis and visual inspection are consistent with a small bright-green latency label near the extreme right of the gameplay HUD. The visible label uses a compact number followed by `ms`, with examples in the supplied transcription including `75ms`, `86ms`, `108ms`, and `125ms`.

Initial landscape ROI hypothesis, in source-video pixels:

- Left: 1530
- Top: 195
- Right: 1595
- Bottom: 230
- Width: 65 px
- Height: 35 px

This is a candidate crop, not a device-independent fixed coordinate. Production coordinates must be calculated relative to the actual captured game-content bounds, not blindly relative to the full Android display.

## Preliminary visual findings

- The green label is visually detectable in sampled gameplay frames at the expected upper-right location.
- The game scene behind the label changes substantially, so a green-pixel detector alone is not a sufficient text recognizer.
- Some sampled moments do not provide an obviously readable label in the candidate crop. These must be classified as not visible/occluded/unreadable, not converted into guessed values.
- The video contains gameplay scene changes and possible HUD interruptions; the implementation must tolerate missing observations.
- Portrait coordinates cannot be derived reliably from this landscape video. A real portrait capture is still required.

## OCR contract proposal

Accept a sample only when all checks pass:

1. The text recognizer returns a complete token matching `^\\d{2,3}ms$` after conservative whitespace normalization.
2. The numeric component is within the configured plausible parser range. The parser range is a syntax guard, not a statement about CODM's full possible latency range.
3. OCR confidence meets a calibrated threshold. The initial 0.90 proposal is provisional and must not be treated as validated.
4. The crop is not classified as occluded or outside the gameplay HUD.
5. The sample receives both wall-clock and monotonic timestamps and is not fabricated by interpolation.

The green-channel/color cue is optional supporting evidence only. It must not be a hard requirement because anti-aliasing, transparency, scaling, and scene contrast can change pixel colors.

## Validation still required

- Build a labeled set of frames with human-verified ground truth values and negative/occluded examples.
- Measure exact-match accuracy, false acceptance rate, rejection rate, and missing-read rate.
- Test several crop margins around the candidate ROI to avoid clipping glyphs while excluding unrelated HUD content.
- Test landscape and portrait separately.
- Calibrate the confidence threshold from measured results rather than choosing it by intuition.
- Verify sampling cadence against short-lived spikes; do not assume one read per second is sufficient.
- Validate MediaProjection consent, foreground-service lifecycle, stop/revocation handling, and bounded in-memory processing on Android 14 / TECNO CK6.

## Non-claims

- No OCR accuracy percentage has been established.
- No complete frame-by-frame transcription has been established.
- The displayed CODM value remains `GAME_REPORTED_PING`, not an independently measured network RTT.
- This video does not identify the match server or prove which network path carried game traffic.
- No change to HEV, routing, DNS, or the existing NOVA PING interface is included in this calibration document.
