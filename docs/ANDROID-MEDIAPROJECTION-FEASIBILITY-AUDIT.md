# Android MediaProjection Feasibility Audit — NOVA PING

## Scope

Read-only source audit on `design/game-reported-ping-observer-v1`. No Android code or manifest was modified by this audit.

## Source findings

### Manifest

File: `app/src/main/AndroidManifest.xml`

- Existing `NovaVpnService` is declared as a VPN service and uses foreground service type `specialUse`.
- Existing `NetworkMonitorService` also uses `specialUse`.
- The manifest currently declares `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_SPECIAL_USE`.
- No `FOREGROUND_SERVICE_MEDIA_PROJECTION` permission is currently declared.
- No dedicated service with `android:foregroundServiceType="mediaProjection"` is currently declared.
- No screen-capture component is declared in the manifest.

### Build configuration

File: `app/build.gradle.kts`

- `compileSdk = 35`
- `targetSdk = 35`
- `minSdk = 26`
- Kotlin/JVM target 17.
- No OCR/ML Kit dependency is currently declared in the app module.

### Activity/service architecture

- `MainActivity` is a native Android `Activity`.
- `NovaVpnService` owns VPN/TUN and endpoint-observation lifecycle.
- The existing endpoint observer is coupled to the VPN session and explicit endpoint-observation opt-in.
- The screen-ping observer should be a separate service/controller and should not depend on VPN being active.

## Android 14+ implementation implications

For an app targeting Android 14 or later, MediaProjection requires the dedicated foreground-service permission and a foreground service declared with the `mediaProjection` service type. The app must obtain user consent through the system projection-consent flow before starting each capture session, and must use the consent result/token according to the platform lifecycle. A projection session cannot be silently restarted or reused as if consent were permanent.

The implementation must verify the exact SDK/API behavior against the Android platform documentation and compile-time APIs before coding. It must also handle projection stop callbacks, service teardown, notification visibility, and revocation.

## Recommended isolated design

1. Add a dedicated `GamePingCaptureService` with the `mediaProjection` foreground-service type; do not modify `NovaVpnService` for capture.
2. Initiate capture only from an explicit user action in `MainActivity` and pass the fresh consent result to the service.
3. Capture frames in memory only, crop the HUD region, run OCR locally, then discard each frame.
4. Publish only validated ping samples to a bounded local session collector.
5. Stop capture immediately on projection revocation, explicit stop, or service failure.
6. Keep capture optional and independent of endpoint observation; correlation is enabled only when the user has separately opted into endpoint observation.
7. Avoid adding OCR dependencies until the original recording validates the target HUD area, text scale, color/contrast, and update cadence.

## Outstanding feasibility checks

- Confirm Android 14/15 projection consent flow and service lifecycle against the exact app target SDK.
- Verify behavior on TECNO CK6 / Android 14, including OEM background restrictions.
- Measure OCR accuracy and CPU/battery cost using the original recording and live device frames.
- Decide OCR engine only after the visual benchmark; no OCR library is selected by this audit.
- Test orientation, resolution, display scaling, HUD relocation, overlay occlusion, and low-confidence rejection.
- Define whether MediaProjection capture can coexist with the game's rendering and the existing VPN tunnel without unacceptable frame drops.

## Explicit non-findings

This audit does not prove that OCR can reliably read every CODM HUD configuration. It does not establish the match-server endpoint or route. It does not implement capture, OCR, packet probing, or routing changes.

## Gate

Do not implement or publish an APK until the original recording is inspected and the Android 14 MediaProjection lifecycle is validated in a small isolated prototype.
