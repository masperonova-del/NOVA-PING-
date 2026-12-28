# Device Validation Gates — NOVA PING / Android 14

## Purpose

Define the minimum on-device checks required before implementing either route discovery or CODM screen-ping OCR. This is a test plan, not an implementation. It does not send probes, capture the screen, change routing, or modify the VPN.

## Target device

- TECNO CK6
- Android 14 / API 34
- App target SDK currently audited as 35
- Existing VPN/TUN service must remain unchanged during the first isolated tests.

## Gate A — Native socket capability (route diagnostic)

### Preconditions

- Run only from an explicit diagnostic screen while the user is not in a CODM match.
- Keep the test foreground and visibly active.
- Use a bounded test duration and a small, fixed number of diagnostic attempts.
- Do not require root, elevated capabilities, shell execution, or raw sockets.
- Do not send probes to an observed CODM endpoint.
- Do not alter VPN routing or DNS.

### Test cases

1. Attempt to create the supported unprivileged IPv4 ICMP datagram socket.
2. Record the exact success/failure result and errno; do not silently fall back to raw sockets.
3. Verify whether IPv4 TTL can be configured on that socket.
4. Verify whether extended ICMP error reporting can be enabled and whether an error-queue response can be received.
5. Classify outcomes separately: local socket error, ICMP time-exceeded, destination response, unreachable, and timeout.
6. Repeat only after a clean stop, first with VPN inactive. VPN-active behavior is a separate test and must explicitly identify whether the diagnostic socket uses the VPN or the underlying network.
7. Record device build, app version, ABI, network type, VPN state, and test mode. Do not record packet payloads.

### Pass criteria

- Socket creation, TTL configuration, and error-queue receive behavior are independently demonstrated.
- Failure at any step is reported as unsupported on this device/configuration; there is no privileged fallback.
- The test stops cleanly and does not change the selected network or VPN policy.
- Missing ICMP replies are recorded as timeouts, not interpreted as missing routers or packet loss.

### Stop conditions

Stop immediately on user cancellation, socket error, unexpected route change, VPN state change, or test timeout. Do not run during active gameplay.

## Gate B — MediaProjection lifecycle

### Platform requirements to verify

For target SDK 34+, the app must declare `FOREGROUND_SERVICE_MEDIA_PROJECTION` and a dedicated service with `android:foregroundServiceType="mediaProjection"`. The user must grant consent for each capture session. The projection token is single-use for creating the virtual display; register the stop callback and release the display/surface when capture ends.

Official references:
- https://developer.android.com/develop/background-work/services/fgs/service-types#media-projection
- https://developer.android.com/about/versions/14/behavior-changes-14#media-projection-consent
- https://developer.android.com/media/grow/media-projection

### Pass criteria

- A fresh system consent is requested for every session.
- A visible foreground notification is present during capture.
- The service stops and releases resources on user stop and projection revocation.
- A revoked token cannot be reused and capture cannot silently restart.
- Capture remains independent of the VPN service.
- No screenshot or video frame is persisted or uploaded.

## Gate C — OCR benchmark from the original recording

Do not choose an OCR engine or fixed HUD crop until the original CODM recording is inspected.

Benchmark requirements:
- Compare every accepted OCR sample with the visible HUD value and timestamp.
- Record false accepts, missed values, duplicates, and confidence.
- Test the actual aspect ratio, resolution, display scaling, and HUD layout.
- Reject ambiguous or partially occluded values; never interpolate missing samples.
- Confirm that processing does not create unacceptable game-frame drops or device load.

The existing 26-value series remains provisional until this comparison is complete.

## Gate D — Integration decision

Do not integrate route diagnostics or OCR into the production game path until their isolated gates pass.

A route diagnostic reports the route taken by its own probe, not necessarily CODM's packet route. OCR reports the latency displayed by CODM, not an independent RTT. These sources may be correlated by monotonic timestamps, but correlation alone does not prove server identity or causation.

## Current status

- Gate A: not run on device.
- Gate B: platform requirements documented; no service implemented.
- Gate C: waiting for inspection of the original recording.
- Gate D: blocked until the relevant isolated gates pass.

No app code, manifest, VPN policy, or APK was changed by this plan.
