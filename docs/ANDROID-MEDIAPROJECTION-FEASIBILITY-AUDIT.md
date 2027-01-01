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

## Android 14+ requirements verified against official documentation

For an app targeting Android 14 or later:

1. Declare `android.permission.FOREGROUND_SERVICE` and `android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION`.
2. Declare a dedicated service with `android:foregroundServiceType="mediaProjection"`.
3. From an explicit foreground user action, launch the system consent flow using `MediaProjectionManager.createScreenCaptureIntent()`.
4. Only after the user grants consent, start the foreground service with the media-projection foreground-service type.
5. From that foreground service, obtain the `MediaProjection` using the one-time consent result.
6. Register `MediaProjection.Callback` before creating the virtual display.
7. Call `createVirtualDisplay()` once for that projection instance. Android 14+ treats a projection token as single-use for a capture session; a fresh user consent is required for a new session.
8. On `onStop()`, explicit stop, or service failure, release the virtual display, image reader/surface, frame buffers, and service resources immediately.

For display rotation or size changes, use `VirtualDisplay.resize()` and `VirtualDisplay.setSurface()` rather than attempting a second `createVirtualDisplay()` on the same projection.

The service must display an ongoing notification while active. Capture must never start silently, resume after consent revocation, or reuse an old consent result.

Official references:
- https://developer.android.com/media/grow/media-projection
- https://developer.android.com/develop/background-work/services/fgs/service-types#media-projection
- https://developer.android.com/about/versions/14/behavior-changes-14#media-projection

## Recommended isolated design

1. Add a dedicated `GamePingCaptureService` with the `mediaProjection` foreground-service type; do not modify `NovaVpnService` for capture.
2. Initiate capture only from an explicit user action in `MainActivity` and obtain fresh system consent for every new capture session.
3. Start the correctly typed foreground service only after consent, then obtain the projection token once.
4. Register the projection stop callback before creating one virtual display.
5. Capture frames in memory only, crop the HUD region, run OCR locally, then discard each frame.
6. Publish only validated ping samples to a bounded local session collector.
7. Stop capture immediately on projection revocation, explicit stop, or service failure; release all capture resources.
8. Keep capture optional and independent of endpoint observation; correlation is enabled only when the user has separately opted into endpoint observation.
9. Avoid adding OCR dependencies until the original recording validates the target HUD area, text scale, color/contrast, and update cadence.

## Outstanding feasibility checks

- Verify behavior on TECNO CK6 / Android 14, including OEM background restrictions.
- Measure OCR accuracy and CPU/battery cost using the original recording and live device frames.
- Decide OCR engine only after the visual benchmark; no OCR library is selected by this audit.
- Test orientation, resolution, display scaling, HUD relocation, overlay occlusion, and low-confidence rejection.
- Define whether MediaProjection capture can coexist with the game's rendering and the existing VPN tunnel without unacceptable frame drops.

## Explicit non-findings

This audit does not prove that OCR can reliably read every CODM HUD configuration. It does not establish the match-server endpoint or route. It does not implement capture, OCR, packet probing, or routing changes.

## Gate

Do not implement or publish an APK until the original recording is inspected and the Android 14 MediaProjection lifecycle is validated in a small isolated prototype.
