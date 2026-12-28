# Route probe capability JNI — bounded debug phase 1

This debug-only prototype performs at most three manually initiated IPv4 ICMP echo-datagram probes to the fixed diagnostic destination `1.1.1.1`, using TTL values 1, 2, and 3 in order.

## Per-probe behavior

1. Validate TTL is in the inclusive range 1–3.
2. Open only `socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_ICMP)`.
3. Enable `IP_RECVERR` and set the requested TTL.
4. Send one 8-byte diagnostic payload to `1.1.1.1`.
5. Wait up to 1000 ms and inspect the ICMP error queue or normal echo-reply queue.
6. Classify the result as `TIME_EXCEEDED`, `DESTINATION_UNREACHABLE`, `ECHO_REPLY`, `NO_RESPONSE`, or a local error.
7. Close the socket on every path.

No raw socket, root, shell, hidden API, retry, or privileged fallback is used. The code does not call `VpnService.protect()`, bind a different network, start/stop a VPN, or alter routing. The UI labels the app's active default transport as `VPN_PATH`, `APP_DEFAULT_NETWORK`, or `PATH_UNKNOWN`; this is provenance metadata, not proof of the physical route beyond the Android-reported active network.

## Interpretation limits

- `NO_RESPONSE` means only that no classifiable response was received within the bounded wait. It does not prove that a hop is absent.
- An ICMP response is evidence about this diagnostic socket's path, not CODM's match-server path or in-game ping.
- A displayed responder address is the ICMP error-queue offender or connected peer when available; it is not independently verified as a physical router.
- Android OEM, carrier, firewall, VPN, and network behavior may suppress or transform responses.
- The probe is manually initiated from a debug-only activity. Cancellation is checked between probes; an in-flight probe can take up to its one-second wait to finish.
- The diagnostic payload contains no user data. No payload capture, screenshot, or remote telemetry is added.

## Device validation gate

CI cross-compilation and APK packaging do not establish runtime behavior. On the TECNO CK6, verify:
- the activity and JNI library load;
- results and path label are displayed;
- all sockets close on success, timeout, error, cancellation, and Activity exit;
- no VPN/routing state changes;
- repeatable ICMP responses, if any, are classified correctly.

A timeout or missing response remains inconclusive. Do not promote this prototype to production or describe it as a traceroute/ping-to-CODM feature without separate evidence and review.
