#!/bin/bash
#
# Generates the self-signed server certificate (CN=localhost) for the TLS listener of the local HiveMQ broker.
# keystore.jks is not in the repository (*.jks is ignored, and a private key does not belong there):
# run this once before the first "docker compose up". Needs keytool (any JDK).
#
# Usage: ./hivemq-conf/generate-keystore.sh [--force]

set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
KEYSTORE="$DIR/keystore.jks"

if [ -e "$KEYSTORE" ] && [ "${1:-}" != "--force" ]; then
    echo "$KEYSTORE already exists (use --force to replace it)"
    exit 0
fi
# A missing mount source makes Docker create a directory at that path
[ -d "$KEYSTORE" ] && rmdir "$KEYSTORE"
rm -f "$KEYSTORE"

keytool -genkeypair -alias hivemq -keyalg RSA -keysize 2048 -sigalg SHA256withRSA -validity 825 \
    -dname "CN=localhost" -ext "SAN=dns:localhost,ip:127.0.0.1" \
    -storetype PKCS12 -keystore "$KEYSTORE" -storepass changeme -keypass changeme
echo "Created $KEYSTORE (password: changeme, valid 825 days)"
