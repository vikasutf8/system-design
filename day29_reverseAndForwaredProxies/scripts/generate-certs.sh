#!/usr/bin/env bash
# Generate a self-signed TLS certificate for localhost.
# Do not use this certificate in production; use Let's Encrypt or your CA.
set -euo pipefail

# Resolve the repo's nginx/certs directory regardless of where the script is run.
CERT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../nginx/certs" && pwd)"

# Create the directory if it does not exist.
mkdir -p "$CERT_DIR"

# Generate a 2048-bit RSA key and a self-signed certificate valid for 365 days.
openssl req \
  -x509 \
  -nodes \
  -newkey rsa:2048 \
  -sha256 \
  -days 365 \
  -keyout "$CERT_DIR/server.key" \
  -out "$CERT_DIR/server.crt" \
  -subj "/C=IN/ST=Karnataka/L=Bengaluru/O=Day29 Lab/OU=Learning/CN=localhost" \
  -addext "subjectAltName=DNS:localhost,IP:127.0.0.1"

# Restrict the private key to the current user.
chmod 600 "$CERT_DIR/server.key"

# Print the generated paths for convenience.
echo "Generated:"
echo "  $CERT_DIR/server.crt"
echo "  $CERT_DIR/server.key"
echo
echo "Verify with:"
echo "  openssl x509 -in $CERT_DIR/server.crt -noout -subject -dates -ext subjectAltName"
