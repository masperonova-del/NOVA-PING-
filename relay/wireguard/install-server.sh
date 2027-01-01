#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || fail "Commande requise absente: $1"; }

[[ "$EUID" -eq 0 ]] || fail "Exécuter avec sudo/root."
[[ "$#" -eq 1 && -f "$1" ]] || fail "Usage: sudo bash install-server.sh /path/to/server.env"
ENV_FILE="$1"

# server.env must be an administrator-owned file. Never source an untrusted file.
# shellcheck disable=SC1090
set -a
source "$ENV_FILE"
set +a

: "$NOVA_RELAY_ENDPOINT"
: "$NOVA_RELAY_LISTEN_PORT"
: "$NOVA_RELAY_INTERFACE"
: "$NOVA_RELAY_CLIENT_PUBLIC_KEY"
: "$NOVA_RELAY_UPLINK_INTERFACE"

[[ "$NOVA_RELAY_ENDPOINT" =~ ^[A-Za-z0-9.:-]{1,253}$ ]] || fail "Endpoint invalide: hôte/IP uniquement, sans schéma ni port."
[[ "$NOVA_RELAY_ENDPOINT" != "relay.example.net" ]] || fail "Remplacer l'endpoint d'exemple avant installation."
[[ "$NOVA_RELAY_LISTEN_PORT" =~ ^[0-9]{1,5}$ ]] || fail "Port UDP invalide."
(( NOVA_RELAY_LISTEN_PORT >= 1 && NOVA_RELAY_LISTEN_PORT <= 65535 )) || fail "Port UDP hors limites."
[[ "$NOVA_RELAY_INTERFACE" =~ ^[A-Za-z0-9_.-]{1,15}$ ]] || fail "Nom d'interface invalide."
[[ "$NOVA_RELAY_CLIENT_PUBLIC_KEY" =~ ^[A-Za-z0-9+/]{43}=$ ]] || fail "Clé publique client WireGuard mal formée."
CLIENT_KEY_BYTES="$(printf '%s' "$NOVA_RELAY_CLIENT_PUBLIC_KEY" | base64 --decode 2>/dev/null | wc -c | tr -d ' ')"
[[ "$CLIENT_KEY_BYTES" == "32" ]] || fail "La clé publique client doit décoder en 32 octets."

[[ ! -e "/etc/wireguard/$NOVA_RELAY_INTERFACE.conf" ]] || fail "Configuration existante: /etc/wireguard/$NOVA_RELAY_INTERFACE.conf. Refus d'écraser."
[[ ! -e /etc/sysctl.d/99-nova-relay-forwarding.conf ]] || fail "Fichier sysctl NOVA déjà présent. Audit manuel requis."

[[ -r /etc/os-release ]] || fail "Distribution Linux non identifiée."
. /etc/os-release
[[ "$ID" == "ubuntu" || "$ID" == "debian" ]] || fail "Seuls Ubuntu et Debian sont pris en charge."

need ip
if [[ -z "$NOVA_RELAY_UPLINK_INTERFACE" ]]; then
  NOVA_RELAY_UPLINK_INTERFACE="$(ip -4 route get 1.1.1.1 | awk '{for (i=1;i<=NF;i++) if ($i=="dev") {print $(i+1); exit}}')"
fi
[[ "$NOVA_RELAY_UPLINK_INTERFACE" =~ ^[A-Za-z0-9_.-]{1,15}$ ]] || fail "Interface IPv4 sortante introuvable."
ip link show "$NOVA_RELAY_UPLINK_INTERFACE" >/dev/null 2>&1 || fail "Interface sortante inconnue."
V4_UPLINK="$(ip -4 route get 1.1.1.1 | awk '{for (i=1;i<=NF;i++) if ($i=="dev") {print $(i+1); exit}}')"
[[ "$V4_UPLINK" == "$NOVA_RELAY_UPLINK_INTERFACE" ]] || fail "L'interface configurée ne correspond pas à la route IPv4 par défaut."

# The Android profile routes both address families into WireGuard. Require IPv6
# egress rather than silently creating an IPv4-only relay.
ip -6 route get 2606:4700:4700::1111 >/dev/null 2>&1 || fail "Aucune route IPv6 sortante: profil dual-stack refusé."
V6_UPLINK="$(ip -6 route get 2606:4700:4700::1111 | awk '{for (i=1;i<=NF;i++) if ($i=="dev") {print $(i+1); exit}}')"
[[ "$V6_UPLINK" == "$NOVA_RELAY_UPLINK_INTERFACE" ]] || fail "Les routes IPv4/IPv6 utilisent des interfaces différentes."

if ! command -v wg >/dev/null 2>&1 || ! command -v iptables >/dev/null 2>&1 || ! command -v ip6tables >/dev/null 2>&1; then
  need apt-get
  export DEBIAN_FRONTEND=noninteractive
  apt-get update
  apt-get install -y wireguard-tools iptables
fi
need wg
need systemctl
need iptables
need ip6tables

install -d -m 700 /etc/wireguard
SERVER_PRIVATE_KEY="$(wg genkey)"
SERVER_PUBLIC_KEY="$(printf '%s' "$SERVER_PRIVATE_KEY" | wg pubkey)"
CONFIG_PATH="/etc/wireguard/$NOVA_RELAY_INTERFACE.conf"
TMP_CONFIG="$(mktemp)"
trap 'rm -f "$TMP_CONFIG"' EXIT

cat > "$TMP_CONFIG" <<EOF
[Interface]
Address = 10.77.0.1/24, fd77:77:77::1/64
ListenPort = $NOVA_RELAY_LISTEN_PORT
PrivateKey = $SERVER_PRIVATE_KEY
SaveConfig = false

PostUp = iptables -A FORWARD -i %i -o $NOVA_RELAY_UPLINK_INTERFACE -s 10.77.0.0/24 -j ACCEPT
PostUp = iptables -A FORWARD -i $NOVA_RELAY_UPLINK_INTERFACE -o %i -d 10.77.0.0/24 -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT
PostUp = iptables -t nat -A POSTROUTING -s 10.77.0.0/24 -o $NOVA_RELAY_UPLINK_INTERFACE -j MASQUERADE
PostDown = iptables -D FORWARD -i %i -o $NOVA_RELAY_UPLINK_INTERFACE -s 10.77.0.0/24 -j ACCEPT
PostDown = iptables -D FORWARD -i $NOVA_RELAY_UPLINK_INTERFACE -o %i -d 10.77.0.0/24 -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT
PostDown = iptables -t nat -D POSTROUTING -s 10.77.0.0/24 -o $NOVA_RELAY_UPLINK_INTERFACE -j MASQUERADE

PostUp = ip6tables -A FORWARD -i %i -o $NOVA_RELAY_UPLINK_INTERFACE -s fd77:77:77::/64 -j ACCEPT
PostUp = ip6tables -A FORWARD -i $NOVA_RELAY_UPLINK_INTERFACE -o %i -d fd77:77:77::/64 -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT
PostUp = ip6tables -t nat -A POSTROUTING -s fd77:77:77::/64 -o $NOVA_RELAY_UPLINK_INTERFACE -j MASQUERADE
PostDown = ip6tables -D FORWARD -i %i -o $NOVA_RELAY_UPLINK_INTERFACE -s fd77:77:77::/64 -j ACCEPT
PostDown = ip6tables -D FORWARD -i $NOVA_RELAY_UPLINK_INTERFACE -o %i -d fd77:77:77::/64 -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT
PostDown = ip6tables -t nat -D POSTROUTING -s fd77:77:77::/64 -o $NOVA_RELAY_UPLINK_INTERFACE -j MASQUERADE

[Peer]
PublicKey = $NOVA_RELAY_CLIENT_PUBLIC_KEY
AllowedIPs = 10.77.0.2/32, fd77:77:77::2/128
EOF

install -m 600 "$TMP_CONFIG" "$CONFIG_PATH"
cat > /etc/sysctl.d/99-nova-relay-forwarding.conf <<'EOF'
net.ipv4.ip_forward=1
net.ipv6.conf.all.forwarding=1
EOF
sysctl --system >/dev/null

# Preserve SSH policy. If UFW is active, add only this relay's ingress and peer routes.
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q "Status: active"; then
  ufw allow "$NOVA_RELAY_LISTEN_PORT/udp"
  ufw route allow in on "$NOVA_RELAY_INTERFACE" out on "$NOVA_RELAY_UPLINK_INTERFACE" from 10.77.0.2/32 to any
  ufw route allow in on "$NOVA_RELAY_INTERFACE" out on "$NOVA_RELAY_UPLINK_INTERFACE" from fd77:77:77::2/128 to any
  ufw reload
fi

systemctl enable --now "wg-quick@$NOVA_RELAY_INTERFACE"
wg show "$NOVA_RELAY_INTERFACE" >/dev/null

if [[ "$NOVA_RELAY_ENDPOINT" == *:* ]]; then
  FORMATTED_ENDPOINT="[$NOVA_RELAY_ENDPOINT]:$NOVA_RELAY_LISTEN_PORT"
else
  FORMATTED_ENDPOINT="$NOVA_RELAY_ENDPOINT:$NOVA_RELAY_LISTEN_PORT"
fi

printf '\nNOVA RELAY SERVER READY\n'
printf 'Endpoint: %s\n' "$FORMATTED_ENDPOINT"
printf 'Server public key: %s\n' "$SERVER_PUBLIC_KEY"
printf 'Client tunnel addresses: 10.77.0.2/32, fd77:77:77::2/128\n'
printf 'Client DNS suggestion: 1.1.1.1, 2606:4700:4700::1111\n'
printf 'Client private key: generate on Android; it was not created or stored here.\n'
printf 'External firewall: allow inbound UDP %s.\n' "$NOVA_RELAY_LISTEN_PORT"
