#!/usr/bin/env bash
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
SCRIPT="$ROOT/relay/wireguard/install-server.sh"
ENV_EXAMPLE="$ROOT/relay/wireguard/server.env.example"

bash -n "$SCRIPT"
grep -q 'AllowedIPs = 10.77.0.2/32, fd77:77:77::2/128' "$SCRIPT"
grep -q 'SaveConfig = false' "$SCRIPT"
grep -q 'NOVA_RELAY_CLIENT_PUBLIC_KEY' "$SCRIPT"
grep -q 'ip -6 route get' "$SCRIPT"
grep -q 'wg genkey' "$SCRIPT"
grep -q 'install -m 600' "$SCRIPT"

if grep -Eq 'PrivateKey[[:space:]]*=[[:space:]]*[A-Za-z0-9+/]{43}=' "$ENV_EXAMPLE"; then
  echo "A private WireGuard key must never appear in the example environment file." >&2
  exit 1
fi

if grep -Eq 'AllowedIPs[[:space:]]*=[[:space:]]*0.0.0.0/0' "$SCRIPT"; then
  echo "The server-side peer must be restricted to its assigned tunnel addresses." >&2
  exit 1
fi

echo "NOVA relay server static checks passed."
