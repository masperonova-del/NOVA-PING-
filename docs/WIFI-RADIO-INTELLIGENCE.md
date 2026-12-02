# Wi-Fi Radio Intelligence

## Purpose

Expose a conservative interpretation of Android's local Wi-Fi radio metadata so NOVA PING can identify a potentially weak wireless link before investigating upstream network conditions.

## Inputs

- RSSI in dBm, when Android provides a valid value.
- Negotiated Wi-Fi link speed in Mbit/s, when available.
- Radio frequency, classified into 2.4 GHz, 5 GHz, 6 GHz, or unknown.

On Android 10 and later, metadata is read from the active Wi-Fi network's `NetworkCapabilities.transportInfo`. Older Android versions use the legacy `WifiManager.connectionInfo` fallback. If Android redacts or withholds the metadata, the dashboard reports it as unavailable instead of substituting another network's radio data.

Invalid or unavailable values are omitted rather than replaced with estimates.

## RSSI interpretation

- At least -55 dBm: excellent.
- -56 to -67 dBm: good.
- -68 to -75 dBm: fair.
- Below -75 dBm: weak.

These are practical diagnostic bands, not guarantees of latency, packet delivery, throughput, or gaming performance.

## Product boundaries

- Link speed is the negotiated local Wi-Fi PHY rate, not measured Internet throughput.
- RSSI is not ping and does not identify congestion, interference, router queueing, ISP routing, or CODM match-server location.
- No SSID, BSSID, IP address, or radio history is persisted by this component.
- No network setting, DNS, route, or VPN state is changed.
- Recommendations are advisory and must be verified with repeated measurements and CODM's in-game ping.
