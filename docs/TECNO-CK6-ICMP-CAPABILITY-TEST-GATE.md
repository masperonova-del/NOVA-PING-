# TECNO CK6 — Unprivileged ICMP Capability Gate

## Purpose

Define the smallest on-device experiment needed before implementing route discovery. This is a capability test, not a traceroute product feature. It must run inside a NOVA PING debug build process so Android app sandbox behavior is tested, not inferred from Termux.

## Hard boundaries

- User starts the test manually from a visible diagnostic screen.
- No VPN start/stop, no `VpnService.protect()`, no socket binding change, and no route modification.
- The test uses the currently selected Android `Network` only if the UI explicitly displays it; otherwise it uses the app's default network and labels it as such.
- No raw ICMP socket, root, shell command, external executable, hidden API, or privileged capability.
- Maximum one destination selected from a small documented public diagnostic set; maximum 3 TTL values; one probe per TTL; timeout capped at 1000 ms.
- No CODM traffic or match-server endpoint is used.
- Do not retain packet contents. Keep only socket result, errno, ICMP type/code if safely decoded, elapsed time, selected network identity class, and whether VPN is active.
- A timeout is recorded as `NO_RESPONSE`, never as proof that a hop or router does not exist.
- User can cancel; all sockets and native resources close on cancellation or screen exit.

## Experiment stages

### A. Socket creation

Attempt an unprivileged IPv4 ICMP datagram socket (`AF_INET`, `SOCK_DGRAM`, `IPPROTO_ICMP`). Record success or exact errno. Do not fall back to `SOCK_RAW`.

### B. Error-queue capability

Only if A succeeds:
- Enable `IP_RECVERR` on that socket.
- Set TTL to 1, then 2, then 3 in separate bounded sends to the selected diagnostic destination.
- Send one minimal ICMP echo request per TTL.
- Poll/receive with a strict 1000 ms timeout and inspect `MSG_ERRQUEUE` where supported.
- Decode only the kernel-provided extended error and ICMP type/code. Reject malformed/truncated ancillary data.
- Distinguish echo reply, ICMP time-exceeded, destination-unreachable, local socket error, and no response.
- Stop after the third TTL or first cancellation.

### C. Path provenance

The UI must display the socket's actual path mode:
- `APP_DEFAULT_NETWORK` if the app default network is used;
- `SELECTED_NETWORK` only if the socket was successfully bound to the user-selected Android `Network`;
- `VPN_PATH` only if the socket actually traverses the active VPN;
- `UNDERLYING_NETWORK` only if the app explicitly and successfully bound to that network.

Do not infer VPN/underlay from a checkbox or user preference. Do not call `VpnService.protect()` as an automatic fallback. If path cannot be established, label it `PATH_UNKNOWN` and do not compare it with game-reported ping.

## Result schema

A test report may contain:
- Android API level and app build identifier;
- ABI and native library build identifier;
- socket type/protocol and socket-creation result;
- exact errno on failure;
- IP_RECVERR enable result and exact errno;
- per-TTL send result, timeout/result classification, ICMP type/code when validated, and monotonic elapsed time;
- path provenance and whether it was positively verified;
- cancellation and cleanup result.

Do not include screenshots, packet payloads, user IP address, remote endpoint lists, or raw packet captures.

## Pass/fail gate

**PASS** only when:
1. the unprivileged datagram socket opens without privileged fallback;
2. the kernel accepts the required error-queue option;
3. at least one response is decoded correctly and repeatably on the target device, or the intended supported behavior is otherwise demonstrated with a controlled test endpoint;
4. cancellation and cleanup work;
5. the actual network path is positively labeled;
6. the same native module loads on the target device ABI.

**FAIL / STOP** if socket creation or error-queue support is denied, ICMP ancillary data cannot be decoded reliably, the path is ambiguous, or cleanup fails. Record the exact errno/result. Do not add raw-socket/root/shell fallbacks.

A single timeout is inconclusive and is not a PASS or FAIL for kernel capability by itself. Repeat only within the fixed three-probe budget and report no response.

## Why this must be an app-process test

A Termux experiment runs under a different package identity, SELinux domain, permission state, and possibly different network binding. Its success or failure cannot certify what the NOVA PING app process can do. The final gate must execute through NOVA PING's own JNI library on the TECNO CK6.

## Current status

Not executed. The assistant cannot operate the physical TECNO CK6 or grant Android consent remotely. This document is a test specification only; no native probe code or APK has been created. The next implementation unit is a tiny, isolated capability-test JNI library and a user-triggered debug screen, not a general traceroute implementation.
