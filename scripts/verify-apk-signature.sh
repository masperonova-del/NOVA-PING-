#!/usr/bin/env bash
set -euo pipefail

APK="${1:?Usage: verify-apk-signature.sh APK KEYSTORE ALIAS APKSIGNER}"
KEYSTORE="${2:?Missing keystore path}"
ALIAS="${3:?Missing key alias}"
APKSIGNER="${4:?Missing apksigner path}"

: "${NOVA_KEYSTORE_PASSWORD:?NOVA_KEYSTORE_PASSWORD must be set in the environment}"
test -s "$APK"
test -s "$KEYSTORE"
test -x "$APKSIGNER"

expected_sha256="$(
  keytool -exportcert \
    -alias "$ALIAS" \
    -keystore "$KEYSTORE" \
    -storepass:env NOVA_KEYSTORE_PASSWORD |
    sha256sum | awk '{print tolower($1)}'
)"

# Keep the complete verifier output available for diagnostics if the SDK
# changes its wording; never silently treat an unparseable result as valid.
apk_output="$("$APKSIGNER" verify --print-certs "$APK" 2>&1)"
actual_sha256="$(
  printf '%s\n' "$apk_output" |
    sed -nE 's/.*certificate SHA-256 digest:[[:space:]]*([[:xdigit:]:]+).*/\1/ip' |
    head -n 1 |
    tr -d ':' |
    tr '[:upper:]' '[:lower:]'
)"

if [[ -z "$actual_sha256" ]]; then
  echo "Could not read the APK signer certificate digest. apksigner output:" >&2
  printf '%s\n' "$apk_output" >&2
  exit 1
fi

if [[ "$actual_sha256" != "$expected_sha256" ]]; then
  echo "APK signing certificate does not match the configured persistent keystore." >&2
  echo "Expected SHA-256: $expected_sha256" >&2
  echo "APK SHA-256: $actual_sha256" >&2
  exit 1
fi

printf 'Persistent signing certificate verified.\nSHA-256: %s\n' "$actual_sha256"
