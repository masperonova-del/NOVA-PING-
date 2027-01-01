# Native Build and ABI Packaging Audit — NOVA PING

## Scope

Read-only audit of the repository tree and the exact CI/build files at commit `27507434baa82d24f22284551886f5055bbaf542` on `design/game-reported-ping-observer-v1`. No build scripts, native sources, Gradle files, or APKs were modified by this audit.

## Findings

### 1. No app-level CMake / externalNativeBuild integration

- `app/build.gradle.kts` applies only Android application and Kotlin Android plugins.
- It declares no `externalNativeBuild`, CMake path, ndkBuild path, or ABI filters.
- No `app/src/main/cpp/CMakeLists.txt` exists at this audited commit.
- Therefore, a new native module cannot be added by assuming an existing app-level CMake project.

### 2. Existing HEV build pipeline is CI-generated

File: `.github/workflows/android-ci.yml`

- CI installs Android NDK `27.2.12479018`.
- `scripts/prepare-hev-metadata.sh` checks out the pinned upstream HEV revision `75dbc1e9ace6c70d3d1b94df7c283efe1de7effc`.
- The script stages the portable metadata C sources and applies three maintained patches.
- CI calls `ndk-build` with HEV's `Android.mk` and `Application.mk`, targeting `android-26`.
- It builds `arm64-v8a`, `armeabi-v7a`, `x86`, and `x86_64`.
- The generated `libhev-socks5-tunnel.so` files are copied into `app/src/main/jniLibs/<abi>/` inside the CI workspace and packaged into APKs. They are generated outputs, not committed binaries.

### 3. Existing native metadata is not a standalone JNI library

- `native/metadata/*.c` is compiled for host-native unit/sanitizer tests.
- CI cross-compiles those C files for Android targets as object files and compiles an atomic ABI probe. This validates compiler compatibility but does not link or package a standalone JNI shared library.
- JNI exports currently belong to the patched HEV shared library and are specifically named for `HevMetadataNative` / `HevTunnelNative`.
- The existing JNI bridge is dedicated to HEV metadata and tunnel lifecycle. It must not be repurposed as a generic route-probe boundary.

### 4. CI trigger consideration

The workflow's `push.branches` includes `fix/gni-tunnel-data-path-evidence-v2`, but not the current design branch `design/game-reported-ping-observer-v1`. Its pull-request target list also does not include that design branch as a base (the PR base is the fix branch). The workflow has `workflow_dispatch`.

Thus a normal push to the design branch is not configured to trigger this workflow. A maintainer-triggered manual run can select the design branch, subject to repository permissions. Do not claim that PR #106 automatically receives the full Android CI from this workflow without verifying the Actions run.

## Recommended architecture for a future route-probe module

If on-device feasibility is approved, add a distinct native module and shared library with its own JNI owner, for example `libnova-route-probe.so`. Do not add route probing to HEV's patched source or JNI symbols.

The module should be built in a separate NDK build directory using the already pinned NDK version and Android API floor 26, then staged into generated `app/src/main/jniLibs/<abi>/` for all supported ABIs. The app should load it only when the user explicitly starts a route diagnostic. It must not start or modify the VPN tunnel.

Before adding that module, verify:
- the unprivileged ICMP datagram socket and required error-queue behavior on the TECNO CK6 / Android 14;
- exact NDK headers/constants and error-queue ABI for all four build ABIs;
- socket binding to the intended Android `Network`;
- JNI symbol and library-load checks for every ABI;
- resource cleanup, bounded cancellation, and native tests;
- explicit VPN/underlay path labeling.

If the device denies the unprivileged socket or the kernel does not deliver decodable ICMP errors, stop the experiment. Do not silently switch to raw sockets, root, shell utilities, or a different route.

## CI recommendation

Add a separate route-probe native build/test/package job only after a real module exists. It should:
- compile with `-Wall -Wextra -Werror -pedantic`;
- run host unit tests and sanitizers for portable parsing logic;
- cross-compile/link the shared library for all four ABIs;
- inspect JNI exports with `llvm-readelf`;
- package the library into a test APK and verify each `lib/<abi>/libnova-route-probe.so` entry;
- keep PR builds test-only and preserve existing signing restrictions.

Add the design branch to push triggers only if the team intends every documentation/design commit to consume the Android CI quota. A manual workflow dispatch is sufficient for occasional verification.

## Decision

The native build path is now identified. A separate NDK module is technically compatible with the repository's existing CI packaging pattern, but the ICMP socket capability on the target device remains unverified. No route-probe code should be written or packaged until the on-device feasibility experiment passes.

## Explicit non-findings

This audit does not prove that ICMP error-queue behavior works on the TECNO CK6 or carrier. It does not identify CODM's match server, exact game route, or in-game RTT. No native module, app code, Gradle config, CI workflow, manifest, or APK was changed.
