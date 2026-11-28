#!/usr/bin/env bash
# End-to-end smoke test for the Day 29 reverse proxy lab.
# Requires: curl, node (for JSON parsing), and a running compose stack.
set -euo pipefail

# Base HTTPS URL; override with BASE=... if your host/port differ.
BASE="${BASE:-https://localhost:8443}"

# -s silent, -k accept the self-signed certificate.
CURL=(curl -sk)

# Extract a dotted field from JSON on stdin, e.g. `json_field serverId`.
json_field() {
  node -e '
    let data = "";
    process.stdin.on("data", (chunk) => (data += chunk));
    process.stdin.on("end", () => {
      const body = JSON.parse(data);
      const value = process.argv[1]
        .split(".")
        .reduce((acc, key) => (acc == null ? acc : acc[key]), body);
      console.log(value ?? "");
    });
  ' "$1"
}

echo "== 1. HTTP -> HTTPS redirect =="
curl -s -o /dev/null -w "http://localhost:8080/api/info -> %{http_code} %{redirect_url}\n" \
  "http://localhost:8080/api/info"

echo
echo "== 2. Health through HTTPS =="
"${CURL[@]}" "$BASE/api/health" | json_field status

echo
echo "== 3. Load balancing (9 requests) =="
for _ in $(seq 1 9); do
  "${CURL[@]}" "$BASE/api/info" | json_field serverId
done | sort | uniq -c

echo
echo "== 4. Client IP preservation =="
"${CURL[@]}" -H 'X-Forwarded-For: 203.0.113.7' "$BASE/api/info" | node -e '
  let data = "";
  process.stdin.on("data", (chunk) => (data += chunk));
  process.stdin.on("end", () => {
    const body = JSON.parse(data);
    console.log(JSON.stringify({
      serverId: body.serverId,
      clientIpSeenByNode: body.clientIp,
      xRealIp: body.xRealIp,
      xForwardedFor: body.xForwardedFor,
      xForwardedProto: body.xForwardedProto,
      xForwardedPort: body.xForwardedPort,
    }, null, 2));
  });
'

echo
echo "== 5. POST /api/echo =="
"${CURL[@]}" -X POST "$BASE/api/echo" \
  -H 'Content-Type: application/json' \
  -d '{"name":"Vikas","topic":"reverse proxy","day":29}' \
  | node -e '
    let data = "";
    process.stdin.on("data", (chunk) => (data += chunk));
    process.stdin.on("end", () => {
      const body = JSON.parse(data);
      console.log(JSON.stringify({
        serverId: body.serverId,
        received: body.received,
        contentType: body.contentType,
        xRealIp: body.xRealIp,
      }, null, 2));
    });
  '

echo
echo "== 6. Static asset cache headers =="
"${CURL[@]}" -I "$BASE/static/index.html" \
  | grep -Ei '^(HTTP/|cache-control:|expires:|content-type:)'

echo
echo "== 7. Proxy cache MISS then HIT =="
CACHE_URL="$BASE/api/cached?demo=$(date +%s)"
echo -n "first:  "
"${CURL[@]}" -D - -o /dev/null "$CACHE_URL" | grep -i '^x-cache-status:' | tr -d '\r'
echo -n "second: "
"${CURL[@]}" -D - -o /dev/null "$CACHE_URL" | grep -i '^x-cache-status:' | tr -d '\r'

echo
echo "All smoke checks completed."
