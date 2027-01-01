# NOVA PING — WireGuard relay server v1

This directory contains the first **server-side prototype** for a NOVA-managed relay. It uses the standard Linux WireGuard implementation; it is not an external VPN-provider integration.

## Scope

The prototype provisions one Linux relay and one Android peer:

- encrypted WireGuard transport with server identity pinned by its public key;
- one client peer, restricted on the server to its assigned IPv4 and IPv6 tunnel addresses;
- IPv4 and IPv6 forwarding through the server's physical uplink;
- a single UDP listening port;
- server private key generated on the server and kept in a root-only configuration file;
- client private key generated on the Android device and never sent to this installer.

This is a controlled forwarding baseline, **not yet a gaming optimizer**. It does not select routes, identify CODM match servers, prioritize game packets, provide a relay pool, expose a control API, or prove lower in-game latency. A relay can add latency. It must be measured against direct connectivity.

## Supported host

- Ubuntu or Debian with systemd.
- A public endpoint reachable by the client.
- Working IPv4 and IPv6 default routes on the same uplink interface.
- Permission to enable IP forwarding.
- The host firewall and provider firewall must permit the selected UDP port.

The current profile intentionally requires dual-stack egress because the Android client factory routes both 0.0.0.0/0 and ::/0 into WireGuard. An IPv4-only server would leave IPv6 behavior unverified. The script therefore refuses to install without a working IPv6 route.

The IPv6 tunnel uses a ULA prefix and NAT66 at the relay. This is a pragmatic first test configuration, not a claim that NAT66 is the ideal long-term IPv6 architecture. A later production design should prefer a provider-routed IPv6 prefix where available.

## Provisioning

1. Create a Linux server you control. No server is provisioned by this repository.
2. Generate the WireGuard **client** key pair on the Android device or a trusted local device. Keep the private key on that device. Only the client public key is needed by the server.
3. Copy server.env.example to server.env on the server.
4. Set:
   - NOVA_RELAY_ENDPOINT: public hostname or IP only; do not include a scheme or port.
   - NOVA_RELAY_LISTEN_PORT: UDP port, default 51820.
   - NOVA_RELAY_CLIENT_PUBLIC_KEY: the Android peer's public key.
   - NOVA_RELAY_UPLINK_INTERFACE: optional; leave empty for IPv4 default-route detection.
5. Review the script before running it. It installs wireguard-tools and iptables, writes /etc/wireguard/wg0.conf, enables IPv4/IPv6 forwarding, and starts wg-quick@wg0.
6. Run as root:

       sudo install -m 600 server.env /root/nova-relay-server.env
       sudo bash install-server.sh /root/nova-relay-server.env

7. In the hosting provider's network firewall/security group, allow inbound **UDP 51820** (or the configured port). If UFW is active, the installer adds the corresponding host rules and peer forwarding rules. It does not change the SSH policy.
8. Record the printed server public key and endpoint. These are public values; do not share the server private key or Android private key.

The installer refuses to overwrite an existing WireGuard interface configuration or its sysctl file. It is intentionally not an unattended upgrade script.

## Android peer values

The Android-side profile must use the exact values emitted by the server:

- Interface address: 10.77.0.2/32, fd77:77:77::2/128
- Peer public key: the server public key printed by the installer
- Endpoint: the printed endpoint
- Allowed IPs: 0.0.0.0/0, ::/0
- DNS suggestion: 1.1.1.1, 2606:4700:4700::1111
- Persistent keepalive: 25 seconds

The app's existing configuration factory scopes the VPN to one selected game package through IncludedApplications. NOVA PING itself must not be included. The Android private key must remain memory-only in the app and must never be logged or committed.

## Validation gate

Before testing a game:

1. Confirm systemctl status wg-quick@wg0 is active.
2. Confirm sudo wg show wg0 displays the peer and a recent handshake after the Android client connects.
3. Confirm controlled IPv4 and IPv6 test requests from the client use the relay's egress addresses.
4. Confirm TCP and UDP separately with controlled test endpoints.
5. Confirm disconnect, Android VPN revocation, Wi-Fi/mobile underlay change, server restart, and recovery.
6. Compare direct, local-tunnel, and relay conditions on the same device and network. Keep HTTPS checkpoint latency separate from in-game RTT.

Do not send CODM traffic through the relay until the Android lifecycle handoff is integrated and validated on a physical device. Do not claim a ping improvement from a successful WireGuard handshake.

## Rollback

On the server, stop and disable the interface before removing files:

       sudo systemctl disable --now wg-quick@wg0
       sudo rm -f /etc/wireguard/wg0.conf
       sudo rm -f /etc/sysctl.d/99-nova-relay-forwarding.conf
       sudo sysctl --system

If UFW was active, review and remove only the rules added for the relay port and the two peer routes. Do not flush the firewall or alter SSH rules as a rollback shortcut.

## Current limitations

- No VPS/provider selected or purchased.
- No server deployed or reachable endpoint provisioned.
- No automated peer enrollment, key rotation, API, monitoring, relay selection, or multi-region POP.
- No Android app integration or physical-device test of this server profile yet.
- No CODM match-server RTT or performance improvement established.
