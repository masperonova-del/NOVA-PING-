# Route probe capability JNI — phase 0

This debug-only module tests the app-process capability gate on Android.

It performs exactly two operations:
1. `socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_ICMP)`
2. `setsockopt(IPPROTO_IP, IP_RECVERR)`

The socket is always closed. No ICMP packet is sent. No TTL is changed. No network binding, VPN lifecycle, or routing state is touched. No raw socket, root, shell, or fallback is used.

The debug activity is manually launchable with:

```sh
adb shell am start -n com.novaping.app/.RouteProbeCapabilityActivity
```

This phase does **not** establish traceroute capability. A successful result only authorizes a separately reviewed phase for bounded send/receive behavior. Run it on the TECNO CK6 and report the exact two statuses and errno values.
