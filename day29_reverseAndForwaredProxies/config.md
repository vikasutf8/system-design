# Config — Day 29 Reverse Proxy Lab (line by line)

> **Rule for this file: APPEND ONLY.** Never overwrite. Add new findings under a dated heading at the bottom.

This file explains every meaningful line of:

- `docker-compose.yml`
- `nginx/nginx.conf`
- `nginx/conf.d/default.conf`
- `nginx/snippets/proxy_headers.conf`
- `backend/server.js`
- `backend/Dockerfile`
- `scripts/generate-certs.sh`
- `scripts/smoke-test.sh`
- `postman/Day29-Proxy.postman_collection.json`

Line numbers match the files at the time of writing. If you edit a file, append a dated note at the bottom instead of rewriting history.

---

## 1. File map

```
day29_reverseAndForwaredProxies/
├── docker-compose.yml                 # 3 Node backends + nginx
├── backend/
│   ├── Dockerfile                     # node:22-alpine image
│   └── server.js                      # zero-dependency HTTP API
├── nginx/
│   ├── nginx.conf                     # main context, logging, gzip, cache zone
│   ├── conf.d/default.conf            # upstream, HTTP redirect, HTTPS server, locations
│   ├── snippets/proxy_headers.conf    # shared proxy_set_header + timeouts
│   ├── static/                        # index.html, style.css, app.js
│   └── certs/                         # server.crt + server.key (gitignored)
├── scripts/
│   ├── generate-certs.sh              # self-signed cert for localhost
│   └── smoke-test.sh                  # end-to-end curl checks
├── postman/
│   ├── Day29-Proxy.postman_collection.json
│   └── Day29-Proxy.postman_environment.json
├── problem.md
├── learn.md
└── config.md
```

---

## 2. Prerequisites

| Tool | Version used | Check |
|---|---|---|
| Docker | 29.9.1 | `docker --version` |
| Docker Compose | v5.6.0 | `docker compose version` |
| OpenSSL | 3.6.0 | `openssl version` |
| Node.js (host, for smoke test JSON parsing) | 24.6.0 | `node --version` |
| curl | system | `curl --version` |
| Postman | desktop/web | import collection |

Ports that must be free on the host: **8080** and **8443**.

---

## 3. Step 0 — generate the TLS certificate

Run once from the lab directory:

```bash
./scripts/generate-certs.sh
```

### `scripts/generate-certs.sh` line by line

| Line | Content | Explanation |
|---|---|---|
| 1 | `#!/usr/bin/env bash` | Use the Bash found on `PATH`. |
| 2 | comment | Purpose of the script. |
| 3 | comment | Explicit warning: not for production. |
| 4 | `set -euo pipefail` | Exit on error (`-e`), error on unset variables (`-u`), fail pipelines correctly (`pipefail`). |
| 7 | `CERT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../nginx/certs" && pwd)"` | Resolve the script directory, go up one level, then into `nginx/certs`, independent of the caller's working directory. |
| 10 | `mkdir -p "$CERT_DIR"` | Create the directory if missing; `-p` is idempotent. |
| 13 | `openssl req \` | Start a certificate request command. |
| 14 | `-x509` | Output a self-signed certificate instead of a CSR. |
| 15 | `-nodes` | "No DES": do not encrypt the private key with a passphrase (needed for unattended Nginx start). |
| 16 | `-newkey rsa:2048` | Generate a new 2048-bit RSA private key. |
| 17 | `-sha256` | Sign the certificate with SHA-256. |
| 18 | `-days 365` | Validity period. |
| 19 | `-keyout "$CERT_DIR/server.key"` | Private key output path. |
| 20 | `-out "$CERT_DIR/server.crt"` | Certificate output path. |
| 21 | `-subj "/C=IN/ST=Karnataka/L=Bengaluru/O=Day29 Lab/OU=Learning/CN=localhost"` | Subject fields; `CN=localhost` is the legacy common name. |
| 22 | `-addext "subjectAltName=DNS:localhost,IP:127.0.0.1"` | **Modern** identity check: browsers use SAN, not CN. Both the hostname and the loopback IP are valid. |
| 25 | `chmod 600 "$CERT_DIR/server.key"` | Only the owner can read/write the private key. |
| 28-30 | `echo ...` | Print the generated paths. |
| 32-33 | `echo ...` | Print the verification command. |

Verify:

```bash
openssl x509 -in nginx/certs/server.crt -noout -subject -dates -ext subjectAltName
```

Expected SAN:

```
X509v3 Subject Alternative Name:
    DNS:localhost, IP Address:127.0.0.1
```

Why the cert is gitignored: private keys must never be committed. Each developer generates their own.

---

## 4. Step 1 — start the stack

> The user runs this manually (images must not be pulled by the assistant):
>
> ```bash
> docker compose up -d --build
> ```

Then:

```bash
docker compose ps
docker compose logs -f nginx
```

Expected: `app1`, `app2`, `app3`, `nginx` all `running (healthy)`.

### `docker-compose.yml` line by line

| Line | Content | Explanation |
|---|---|---|
| 1 | comment | Project name purpose. |
| 2 | `name: day29-proxy` | Compose project name. Containers/volumes get prefixed, and `docker compose down` only touches this project. |
| 4 | `services:` | Start of the service definitions. |
| 5-7 | comments | Backend 1 description. |
| 8 | `app1:` | First backend service. |
| 9 | `# Build the image from ./backend/Dockerfile.` | Comment. |
| 10 | `build:` | Build instead of pulling a prebuilt app image. |
| 11 | `context: ./backend` | Build context is the `backend/` directory. |
| 12-16 | `environment:` / `SERVER_ID` / `PORT` / `NODE_ENV` | Runtime identity and port. `SERVER_ID` makes load balancing visible; `PORT` is read by `server.js`; `NODE_ENV=production` is conventional. |
| 17-19 | `expose:` / `- "3000"` | Open port 3000 **inside the Compose network only**. No host port, so clients cannot bypass Nginx. |
| 20-28 | `healthcheck:` / `test: [CMD, node, -e, ...]` | Docker runs Node and calls `fetch('http://127.0.0.1:3000/api/health')`; exit 0 if `r.ok`, exit 1 otherwise. Uses Node's built-in `fetch` (Node 18+). |
| 29 | `interval: 10s` | Probe every 10 seconds. |
| 30 | `timeout: 3s` | A probe taking longer than 3s counts as a failure. |
| 31 | `retries: 5` | Five consecutive failures mark the container unhealthy. |
| 32 | `start_period: 5s` | Grace period before failures count; avoids false alarms during boot. |
| 33-34 | `restart: unless-stopped` | Restart on crash, but respect an explicit `docker compose stop`. |
| 36-38 | comments | Backend 2 description. |
| 39-60 | `app2:` | Identical to `app1`, only `SERVER_ID: app-2` differs. |
| 62-64 | comments | Backend 3 description. |
| 65-86 | `app3:` | Identical to `app1`, only `SERVER_ID: app-3` differs. |
| 88-90 | comments | Nginx description. |
| 91 | `nginx:` | Edge proxy service. |
| 92 | comment | Pinned image rationale. |
| 93 | `image: nginx:1.27-alpine` | Official Nginx 1.27 on Alpine. Pinned tag = reproducible; `http2 on;` requires 1.25.1+. |
| 94-95 | comments | Port mapping explanation. |
| 96 | `ports:` | Publish container ports to the host. |
| 97 | `- "8080:80"` | Host 8080 → container 80 (HTTP redirect server). |
| 98 | `- "8443:443"` | Host 8443 → container 443 (TLS entry point). |
| 99 | comment | Volume explanation. |
| 100 | `volumes:` | Mounts for config, static files, certs, cache, logs. |
| 101 | `./nginx/nginx.conf:/etc/nginx/nginx.conf:ro` | Main config, read-only. A typo here prevents Nginx from starting; fix on the host and `docker compose restart nginx`. |
| 102 | `./nginx/conf.d:/etc/nginx/conf.d:ro` | Site configs. Mounting the directory means added files appear without rebuilding. |
| 103 | `./nginx/snippets:/etc/nginx/snippets:ro` | Shared `proxy_headers.conf`. |
| 104 | `./nginx/static:/var/www/static:ro` | Static files; `root /var/www` in the location maps `/static/...` here. |
| 105 | `./nginx/certs:/etc/nginx/certs:ro` | Certificate + key. Read-only; Nginx only needs to read them. |
| 106 | comment | Persistent data explanation. |
| 107 | `nginx_cache:/var/cache/nginx` | Named volume for proxy cache bodies (matches `proxy_cache_path`). |
| 108 | `nginx_logs:/var/log/nginx` | Named volume for access/error logs. |
| 109 | comment | Startup ordering explanation. |
| 110-116 | `depends_on:` with `condition: service_healthy` | Nginx starts only after **all three** backends pass their healthchecks. This avoids startup 502s. |
| 117 | comment | Healthcheck explanation. |
| 118-123 | `healthcheck: test: [CMD-SHELL, wget ...]` | BusyBox `wget` fetches `https://127.0.0.1/nginx-health`; `--no-check-certificate` accepts the self-signed cert; `-q` quiet; `-O -` write body to stdout. Exit non-zero on failure. |
| 124-127 | `interval/timeout/retries/start_period` | Same healthcheck semantics as the backends. |
| 128 | `restart: unless-stopped` | Keep the edge proxy running. |
| 130 | comment | Named volume explanation. |
| 131 | `volumes:` | Top-level volume declarations. |
| 132-133 | `nginx_cache:` / `nginx_logs:` | Empty declarations let Compose create named volumes with default driver. |

**Why `expose` and not `ports` for app1/app2/app3:** only Nginx should be reachable from the host. This enforces the reverse-proxy boundary and makes `X-Forwarded-*` behavior meaningful.

**Why one `build` per service:** Compose builds an image per service. The three builds share the same context and layer cache, so the second and third are nearly free.

---

## 5. `nginx/nginx.conf` line by line

| Line | Content | Explanation |
|---|---|---|
| 1 | comment | Purpose of `user`. |
| 2 | `user nginx;` | Workers run as the unprivileged `nginx` user; master stays root to bind 80/443. |
| 4 | comment | Worker count rationale. |
| 5 | `worker_processes auto;` | One worker per CPU core. |
| 7 | comment | Error log explanation. |
| 8 | `error_log /var/log/nginx/error.log warn;` | Log warnings and above. Use `info`/`debug` only while diagnosing. |
| 10 | comment | PID file explanation. |
| 11 | `pid /var/run/nginx.pid;` | Location of the master PID; used by `nginx -s reload/stop`. |
| 13 | `events {` | Event-loop settings. |
| 14 | comment | Connection limit explanation. |
| 15 | `worker_connections 1024;` | Max simultaneous connections per worker. |
| 17 | comment | `multi_accept` explanation. |
| 18 | `multi_accept on;` | Accept all pending connections per wakeup instead of one. |
| 19 | `}` | End events. |
| 21 | `http {` | HTTP context: shared by all server blocks. |
| 22 | comment | MIME map explanation. |
| 23 | `include /etc/nginx/mime.types;` | Extension → `Content-Type` mapping (`text/html`, `text/css`, `application/javascript`, ...). |
| 25 | comment | Fallback type explanation. |
| 26 | `default_type application/octet-stream;` | Unknown extensions are served as binary downloads. |
| 28-34 | comments | Access log field documentation. |
| 35-39 | `log_format main ...` | Custom format. Variables: `$remote_addr` (TCP peer), `$remote_user`, `$time_local`, `$request`, `$status`, `$body_bytes_sent`, `$http_referer`, `$http_user_agent`, `$http_x_forwarded_for`, `$upstream_addr`, `$upstream_cache_status`, `$request_time`, `$upstream_response_time`. |
| 41 | comment | Access log explanation. |
| 42 | `access_log /var/log/nginx/access.log main;` | Write access logs using `main`. |
| 44 | comment | `sendfile` explanation. |
| 45 | `sendfile on;` | Kernel sends file data directly to the socket (zero-copy-ish). |
| 47 | comment | `tcp_nopush` explanation. |
| 48 | `tcp_nopush on;` | Coalesce headers and file data into full packets (works with `sendfile`). |
| 50 | comment | `tcp_nodelay` explanation. |
| 51 | `tcp_nodelay on;` | Disable Nagle for small packets, reducing latency for APIs. |
| 53 | comment | Keepalive explanation. |
| 54 | `keepalive_timeout 65;` | Keep idle client connections for 65s. |
| 56 | comment | Version hiding explanation. |
| 57 | `server_tokens off;` | Hide the Nginx version in `Server:` and error pages. |
| 59 | comment | gzip explanation. |
| 60 | `gzip on;` | Compress responses on the fly. |
| 62 | comment | `gzip_vary` explanation. |
| 63 | `gzip_vary on;` | Add `Vary: Accept-Encoding` so caches keep both variants. |
| 65 | comment | Minimum size explanation. |
| 66 | `gzip_min_length 1024;` | Do not compress responses smaller than 1 KB. |
| 68 | comment | Compressible types explanation. |
| 69-70 | `gzip_types ...;` | Compress text, CSS, JSON, JS, XML, SVG. `text/html` is always compressed by default and need not be listed. |
| 72 | comment | Body limit explanation. |
| 73 | `client_max_body_size 2m;` | Reject bodies > 2 MB with 413 before they reach Node. |
| 75-80 | comments | Cache path parameter documentation. |
| 81-85 | `proxy_cache_path /var/cache/nginx/day29 levels=1:2 keys_zone=day29_cache:10m max_size=100m inactive=60m use_temp_path=off;` | Defines the cache. `levels=1:2` = two-level directory fan-out; `keys_zone` = 10 MB shared memory for keys/metadata; `max_size` = 100 MB body cap; `inactive=60m` = evict entries not accessed for 60 min; `use_temp_path=off` = write directly into the cache dir. |
| 87 | comment | Include explanation. |
| 88 | `include /etc/nginx/conf.d/*.conf;` | Load site configs (`default.conf`). |
| 89 | `}` | End `http`. |

**Note on `add_header` inheritance:** server-level `add_header` directives are inherited by a `location` **only if that location declares no `add_header` of its own**. `/api/cached` declares `X-Cache-Status`, so it repeats the security headers explicitly.

---

## 6. `nginx/conf.d/default.conf` line by line

### 6.1 Upstream (lines 1-22)

| Line | Content | Explanation |
|---|---|---|
| 1-3 | comments | Upstream purpose. |
| 4 | `upstream node_backend {` | Named backend pool; referenced by `proxy_pass http://node_backend`. |
| 5-7 | comments | Round-robin is the default; alternatives listed. |
| 9-10 | comments | Passive health-check explanation. |
| 11 | `server app1:3000 max_fails=3 fail_timeout=10s;` | `app1` resolves via Docker DNS. After 3 failures within 10s, Nginx skips it for 10s. |
| 13-14 | `server app2:3000 ...` | Backend 2. |
| 16-17 | `server app3:3000 ...` | Backend 3. |
| 19-20 | comments | Keepalive explanation. |
| 21 | `keepalive 32;` | Keep up to 32 idle upstream connections per worker. Requires HTTP/1.1 + empty `Connection` header. |
| 22 | `}` | End upstream. |

**Round-robin vs `least_conn`:** with three idle backends, `least_conn` can look like round-robin, but round-robin makes rotation deterministic for the demo. Switch to `least_conn;` when request durations vary a lot.

### 6.2 HTTP redirect server (lines 24-45)

| Line | Content | Explanation |
|---|---|---|
| 24-26 | comments | HTTP server purpose. |
| 27 | `server {` | HTTP virtual server. |
| 28 | comment | Listen explanation. |
| 29 | `listen 80;` | IPv4 port 80 inside the container (host 8080). |
| 30 | `listen [::]:80;` | IPv6 equivalent. |
| 32 | comment | `server_name` explanation. |
| 33 | `server_name localhost;` | Match `Host: localhost` (and the default server if no match). |
| 35 | comment | ACME explanation. |
| 36 | `location /.well-known/acme-challenge/ {` | Let's Encrypt HTTP-01 challenge path. |
| 37 | `root /var/www/certbot;` | Files would be served from this directory. Not mounted in this lab (no ACME), kept as documentation. |
| 38 | `}` | End ACME location. |
| 40-41 | comments | Redirect explanation. |
| 42 | `location / {` | Match everything else. |
| 43 | `return 301 https://$host:8443$request_uri;` | Permanent redirect preserving host, port, path, and query. In production on 443: `https://$host$request_uri`. |
| 44 | `}` | End location. |
| 45 | `}` | End HTTP server. |

### 6.3 HTTPS server: TLS (lines 47-93)

| Line | Content | Explanation |
|---|---|---|
| 47-49 | comments | TLS termination explanation. |
| 50 | `server {` | HTTPS virtual server. |
| 51 | comment | Listen explanation. |
| 52 | `listen 443 ssl;` | IPv4 443 with TLS (host 8443). |
| 53 | `listen [::]:443 ssl;` | IPv6 443 with TLS. |
| 55 | comment | HTTP/2 explanation. |
| 56 | `http2 on;` | Enable HTTP/2 (supported since 1.25.1; 1.27 is fine). |
| 58 | comment | `server_name` explanation. |
| 59 | `server_name localhost;` | Must match the certificate SAN. |
| 61 | comment | Certificate explanation. |
| 62 | `ssl_certificate /etc/nginx/certs/server.crt;` | Public certificate chain. |
| 64 | comment | Key warning. |
| 65 | `ssl_certificate_key /etc/nginx/certs/server.key;` | Private key; never commit. |
| 67 | comment | Protocol explanation. |
| 68 | `ssl_protocols TLSv1.2 TLSv1.3;` | Disable TLS 1.0/1.1. |
| 70 | comment | Cipher preference explanation. |
| 71 | `ssl_prefer_server_ciphers off;` | Modern clients choose; server order is not enforced. |
| 73 | comment | Session cache explanation. |
| 74 | `ssl_session_cache shared:SSL:10m;` | 10 MB shared cache for TLS session resumption. |
| 76 | comment | Session timeout explanation. |
| 77 | `ssl_session_timeout 1d;` | Cached sessions last one day. |
| 79 | comment | Session tickets explanation. |
| 80 | `ssl_session_tickets off;` | Disable tickets (better forward secrecy in some threat models; slightly more full handshakes). |
| 82-83 | comments | HSTS explanation. |
| 84 | `add_header Strict-Transport-Security "max-age=31536000; includeSubDomains" always;` | One year HSTS. `always` also adds it to error responses. |
| 86 | comment | MIME sniffing explanation. |
| 87 | `add_header X-Content-Type-Options nosniff always;` | Browsers must not guess content types. |
| 89 | comment | Framing explanation. |
| 90 | `add_header X-Frame-Options SAMEORIGIN always;` | Only same-origin frames. |
| 92 | comment | Referrer explanation. |
| 93 | `add_header Referrer-Policy strict-origin-when-cross-origin always;` | Send full referrer for same-origin, only origin cross-origin. |

### 6.4 `/nginx-health` (lines 95-107)

| Line | Content | Explanation |
|---|---|---|
| 95-97 | comments | Health endpoint purpose. |
| 98 | `location = /nginx-health {` | Exact match; bypasses the proxy. |
| 99 | comment | Content type explanation. |
| 100 | `default_type text/plain;` | Response is plain text. |
| 102 | comment | Log noise explanation. |
| 103 | `access_log off;` | Do not log every Docker health probe. |
| 105 | comment | Response explanation. |
| 106 | `return 200 "nginx ok\n";` | Immediate 200 with body; no upstream involved. |
| 107 | `}` | End location. |

### 6.5 `/static/` (lines 109-125)

| Line | Content | Explanation |
|---|---|---|
| 109-111 | comments | Static content purpose. |
| 112 | `location /static/ {` | Prefix match for static assets. |
| 113-114 | comments | Path mapping explanation. |
| 115 | `root /var/www;` | URI `/static/index.html` → `/var/www/static/index.html`. `root` is safer than `alias` with `try_files`. |
| 117 | comment | Cache header explanation. |
| 118 | `expires 7d;` | Adds `Expires` and `Cache-Control: max-age=604800`. |
| 120 | comment | Log noise explanation. |
| 121 | `access_log off;` | Skip logging static hits. |
| 123 | comment | 404 behavior explanation. |
| 124 | `try_files $uri =404;` | Serve the file if it exists; otherwise return 404 instead of proxying. |
| 125 | `}` | End location. |

### 6.6 `/api/cached` (lines 127-168)

| Line | Content | Explanation |
|---|---|---|
| 127-130 | comments | Cache behavior explanation. |
| 131 | `location = /api/cached {` | Exact match only; `/api/cached/extra` does not hit this cache. |
| 132 | comment | Zone reference. |
| 133 | `proxy_cache day29_cache;` | Use the zone defined in `nginx.conf`. |
| 135 | comment | TTL explanation. |
| 136 | `proxy_cache_valid 200 30s;` | Cache 200 responses for 30s. |
| 137 | `proxy_cache_valid 404 10s;` | Cache 404s briefly (reduces load from repeated bad requests). |
| 139 | comment | Key explanation. |
| 140 | `proxy_cache_key "$scheme$host$request_uri";` | Separate entries per scheme, host, path, and query. |
| 142 | comment | Stale-serving explanation. |
| 143 | `proxy_cache_use_stale error timeout updating http_500 http_502 http_503 http_504;` | Serve stale data during backend failures/refreshes instead of erroring. |
| 145 | comment | Stampede protection. |
| 146 | `proxy_cache_lock on;` | Only one request populates a missing key; others wait. |
| 147 | `proxy_cache_lock_timeout 5s;` | Wait up to 5s for the lock, then proceed without the lock. |
| 149 | comment | Bypass explanation. |
| 150 | `proxy_cache_bypass $http_cache_control;` | If the client sends any `Cache-Control` header, bypass the cache. |
| 151 | `proxy_no_cache $http_cache_control;` | Also do not store that response. |
| 153-154 | comments | `add_header` inheritance explanation. |
| 155-158 | security headers | Repeated because a location-level `add_header` disables server-level inheritance. |
| 160 | comment | Cache status header explanation. |
| 161 | `add_header X-Cache-Status $upstream_cache_status always;` | Expose `MISS`/`HIT`/`EXPIRED`/`BYPASS`/`STALE`. |
| 163 | comment | Snippet explanation. |
| 164 | `include /etc/nginx/snippets/proxy_headers.conf;` | Shared proxy headers/timeouts. |
| 166 | comment | Upstream target. |
| 167 | `proxy_pass http://node_backend;` | Forward to the pool. With no URI part, the original URI is preserved. |
| 168 | `}` | End location. |

**Important:** the cache key includes the query string. `?demo=postman` always maps to the same key, so the Postman request can show MISS then HIT. The browser demo appends `?click=<timestamp>`, so every click is a new key and always MISS — that is intentional for demonstrating cache keys; remove the query to observe HIT.

### 6.7 `/api/` (lines 170-182)

| Line | Content | Explanation |
|---|---|---|
| 170-172 | comments | Uncached API purpose. |
| 173 | `location /api/ {` | Prefix match for all API routes not matched exactly above. |
| 174 | comment | Snippet explanation. |
| 175 | `include /etc/nginx/snippets/proxy_headers.conf;` | Headers, keepalive, timeouts. |
| 177 | comment | Retry explanation. |
| 178 | `proxy_next_upstream error timeout http_502 http_503 http_504;` | Retry the next backend on connection errors, timeouts, and gateway errors. |
| 180 | comment | Upstream target. |
| 181 | `proxy_pass http://node_backend;` | Forward preserving URI and method/body. |
| 182 | `}` | End location. |

**Note:** `proxy_next_upstream` can retry POSTs. Make handlers idempotent or remove POST retries in production if duplicate writes are unacceptable.

### 6.8 `/` (lines 184-193)

| Line | Content | Explanation |
|---|---|---|
| 184-186 | comments | Catch-all purpose. |
| 187 | `location / {` | Lowest-priority prefix; matches everything else. |
| 188 | comment | Snippet explanation. |
| 189 | `include /etc/nginx/snippets/proxy_headers.conf;` | Same headers/timeouts. |
| 191 | comment | Upstream target. |
| 192 | `proxy_pass http://node_backend;` | Forward to Node (which serves the small HTML page or 404 JSON). |
| 193 | `}` | End location. |
| 194 | `}` | End HTTPS server. |

---

## 7. `nginx/snippets/proxy_headers.conf` line by line

| Line | Content | Explanation |
|---|---|---|
| 1 | comment | Keepalive rationale. |
| 2 | `proxy_http_version 1.1;` | Required for upstream keepalive and chunked bodies. |
| 4 | comment | Host explanation. |
| 5 | `proxy_set_header Host $host;` | Forward the hostname the client used (without port). |
| 7 | comment | X-Real-IP explanation. |
| 8 | `proxy_set_header X-Real-IP $remote_addr;` | The immediate TCP peer as seen by Nginx. |
| 10-11 | comments | XFF chain explanation. |
| 12 | `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;` | Append `$remote_addr` to any existing XFF. The last value is the one Nginx added. |
| 14 | comment | Scheme explanation. |
| 15 | `proxy_set_header X-Forwarded-Proto $scheme;` | `https` at the edge, so Node can build correct absolute URLs. |
| 17 | comment | Host/port explanation. |
| 18 | `proxy_set_header X-Forwarded-Host $host;` | Original host. |
| 19 | `proxy_set_header X-Forwarded-Port $server_port;` | Original port (`443` inside the container, not `8443`). |
| 21 | comment | Hop-by-hop header explanation. |
| 22 | `proxy_set_header Connection "";` | Clear `Connection` so the upstream keepalive pool is used. |
| 24 | comment | Connect timeout explanation. |
| 25 | `proxy_connect_timeout 5s;` | Fail fast when a backend is unreachable. |
| 27 | comment | Send timeout explanation. |
| 28 | `proxy_send_timeout 30s;` | Max time to transmit the request to the backend. |
| 30 | comment | Read timeout explanation. |
| 31 | `proxy_read_timeout 30s;` | Max time between two successive reads from the backend. |
| 33 | comment | Buffering explanation. |
| 34 | `proxy_buffering on;` | Nginx buffers the response; a slow client does not tie up a Node connection. |

**Port caveat:** because the host maps `8443 → 443`, `X-Forwarded-Port` is `443`, not `8443`. If the app must generate external URLs, configure the real external port explicitly.

---

## 8. `backend/server.js` line by line (key blocks)

| Lines | Content | Explanation |
|---|---|---|
| 1 | `'use strict';` | Strict mode: catches accidental globals and silent errors. |
| 3-4 | `const http = require('node:http');` | Built-in HTTP server; no dependencies. |
| 5-6 | `const { randomUUID } = require('node:crypto');` | Unique request IDs for log correlation. |
| 8-9 | `const PORT = Number(process.env.PORT || 3000);` | Listen port from the environment. |
| 11-12 | `const SERVER_ID = ...` | Identity returned by `/api/info`; set by Compose. |
| 14-15 | `const MAX_BODY_BYTES = 1024 * 1024;` | 1 MB app-level limit (Nginx enforces 2 MB first). |
| 17-19 | JSDoc | Documents `readBody`. |
| 20 | `function readBody(req) {` | Collects the request stream with a size guard. |
| 22 | `return new Promise(...)` | Async wrapper around stream events. |
| 24 | `const chunks = [];` | Body chunks. |
| 26 | `let size = 0;` | Running byte count. |
| 29-42 | `req.on('data', ...)` | Accumulate chunks; on overflow reject the promise and destroy the socket. |
| 33-39 | size guard | Abort early to avoid unbounded memory use. |
| 45 | `req.on('end', ...)` | Resolve with UTF-8 text. |
| 48 | `req.on('error', reject)` | Propagate socket errors. |
| 52-54 | JSDoc | Documents `requestContext`. |
| 55 | `function requestContext(req, url) {` | Builds the "what did Node actually receive" object. |
| 58 | `serverId` | Which backend served the request. |
| 60 | `requestId` | Unique per request. |
| 62 | `method` | HTTP method. |
| 64 | `path` | Pathname without query. |
| 66 | `query` | Parsed query params. |
| 68 | `clientIp: req.socket.remoteAddress` | TCP peer; behind Nginx this is the Nginx container IP. |
| 70 | `clientPort` | TCP peer port. |
| 72 | `xForwardedFor` | The XFF chain. |
| 74 | `xRealIp` | Nginx's `$remote_addr`. |
| 76 | `xForwardedProto` | Original scheme. |
| 78 | `xForwardedHost` | Original host. |
| 80 | `xForwardedPort` | Original port. |
| 82 | `host` | Forwarded `Host` header. |
| 84 | `userAgent` | Client UA. |
| 86 | `receivedAt` | Backend timestamp. |
| 90-92 | JSDoc | Documents `sendJson`. |
| 93 | `function sendJson(res, status, payload, extraHeaders = {}) {` | JSON helper. |
| 95 | `const body = JSON.stringify(payload, null, 2);` | Pretty JSON for readability. |
| 98-104 | `res.writeHead(...)` | `Content-Type`, `Content-Length`, `X-Backend-Server`, plus caller headers. |
| 107 | `res.end(body);` | Finish the response. |
| 110-112 | JSDoc | Documents the main handler. |
| 113 | `const server = http.createServer(async (req, res) => {` | Async handler allows `await` for body/slow routes. |
| 115 | `const url = new URL(...)` | Parse path/query. |
| 118 | `const context = requestContext(req, url);` | Build context once. |
| 120-133 | `console.log(JSON.stringify({...}))` | One JSON log line per request; visible in `docker compose logs`. |
| 135-144 | `/api/health` | 200 `{status:'ok', serverId, uptimeSeconds}` for Docker/Nginx checks. |
| 146-155 | `/api/info` | Full context + all headers; proves LB and forwarding. Do not expose in production. |
| 157-165 | `GET /api/echo` | Echo query/context. |
| 167-200 | `POST /api/echo` | Read body, parse JSON when `Content-Type` includes `application/json`, echo payload and byte count. 400 on invalid JSON or oversize. |
| 202-221 | `/api/cached` | Returns `Cache-Control: public, max-age=30` and `X-Accel-Expires: 30`; Nginx caches for 30s. |
| 223-241 | `/api/slow?ms=` | Sleeps 0-10s to demonstrate `proxy_read_timeout` (30s) and slow upstreams. |
| 243-266 | `/` | Tiny HTML page naming the backend; useful in a browser. |
| 268-275 | fallback | 404 JSON with path and server ID. |
| 278-282 | `server.listen(PORT, '0.0.0.0', ...)` | Listen on all interfaces inside the container. |
| 284-297 | `shutdown(signal)` | `server.close()` drains in-flight requests; force exit after 10s. `.unref()` lets the timer not keep the process alive. |
| 299-303 | `SIGTERM` / `SIGINT` handlers | Docker sends `SIGTERM` on `docker compose down`; Ctrl+C sends `SIGINT`. |

**Why `clientIp` differs from `xRealIp`:** `clientIp` is the socket peer (Nginx). `xRealIp` is the header Nginx added. Seeing both is the proof that the proxy is doing its job.

---

## 9. `backend/Dockerfile` line by line

| Line | Content | Explanation |
|---|---|---|
| 1 | comment | Image rationale. |
| 2 | `FROM node:22-alpine` | Small official Node 22 image (~50 MB). |
| 4 | comment | Workdir rationale. |
| 5 | `WORKDIR /app` | All following paths are relative to `/app`. |
| 7 | comment | Copy rationale. |
| 8 | `COPY server.js .` | Copy only the server; no `npm install` needed. |
| 10 | comment | Port documentation. |
| 11 | `EXPOSE 3000` | Documents the port; Compose `expose` actually publishes it on the network. |
| 13 | comment | Privilege drop rationale. |
| 14 | `USER node` | Run as the unprivileged `node` user shipped in the image. |
| 16 | comment | Env rationale. |
| 17 | `ENV NODE_ENV=production` | Standard production flag. |
| 19 | comment | Start command. |
| 20 | `CMD ["node", "server.js"]` | Exec form: Node is PID 1 and receives `SIGTERM` directly. |

---

## 10. `scripts/smoke-test.sh` line by line

| Line | Content | Explanation |
|---|---|---|
| 1 | shebang | Bash. |
| 2-3 | comments | Purpose and requirements. |
| 4 | `set -euo pipefail` | Fail fast. |
| 6-7 | `BASE="${BASE:-https://localhost:8443}"` | Override with `BASE=... ./scripts/smoke-test.sh`. |
| 9-10 | `CURL=(curl -sk)` | `-s` silent, `-k` accept the self-signed cert. |
| 12-25 | `json_field()` | Reads JSON on stdin, walks a dotted path (`a.b.c`) with `reduce`, prints the value. Uses host Node. |
| 27-29 | Section 1 | HTTP → HTTPS redirect; prints status code and `redirect_url`. Expected `301` and `https://localhost:8443/api/info`. |
| 31-33 | Section 2 | `GET /api/health`; prints `ok`. |
| 35-39 | Section 3 | 9 requests to `/api/info`; prints counts per `serverId`. Expected roughly 3/3/3. |
| 41-57 | Section 4 | Sends `X-Forwarded-For: 203.0.113.7`; prints `clientIp` (Nginx IP), `xRealIp`, `xForwardedFor` (spoofed + real), `xForwardedProto`, `xForwardedPort`. |
| 59-76 | Section 5 | POST JSON to `/api/echo`; prints echoed body and headers. |
| 78-81 | Section 6 | `HEAD /static/index.html`; prints status + `Cache-Control` + `Expires` + `Content-Type`. |
| 83-89 | Section 7 | Calls `/api/cached?demo=<timestamp>` twice; prints `X-Cache-Status` for each. Expected `MISS` then `HIT`. |
| 91-92 | End | Completion message. |

**Why the cache URL has a timestamp:** a fresh key guarantees the first call is `MISS`. Without it, a previous run could already be cached and the first call would be `HIT`.

**Potential script gotchas:**

- `grep` in sections 6 and 7 exits non-zero if a header is missing, and `set -e` then aborts. That is intentional: a missing header is a real failure.
- The script requires host `node` for JSON parsing. If Node is not installed, replace `json_field` with `jq -r`.
- `curl -I` sends `HEAD`; Nginx serves static files for `HEAD` and returns the same cache headers.

---

## 11. Postman collection

### 11.1 Import

1. Import `postman/Day29-Proxy.postman_collection.json`.
2. Import `postman/Day29-Proxy.postman_environment.json`, or edit the collection variable `baseUrl` to `https://localhost:8443`.
3. **Settings → General → SSL certificate verification → OFF** (self-signed cert).

### 11.2 Requests and assertions

| # | Request | What it proves | Key assertion |
|---|---|---|---|
| 1 | `GET /api/health` | Nginx + Node are up | 200, `status === 'ok'`, `X-Backend-Server` present |
| 2 | `GET /api/info` with `X-Forwarded-For: 203.0.113.7` | Client IP forwarding | `serverId` matches `app-[123]`, `xRealIp`/`xForwardedFor` non-empty, proto `https` |
| 3 | `GET /api/echo?hello=world&day=29` | GET query pass-through | `query.hello === 'world'` |
| 4 | `POST /api/echo` JSON | POST body pass-through | `received.name === 'Vikas'`, JSON content type |
| 5 | `GET /api/cached?demo=postman` (run twice) | Proxy cache | `X-Cache-Status` is `MISS` or `HIT`; second run should be `HIT` |
| 6 | `GET /static/index.html` | Static caching | HTML content type, `Cache-Control` contains `max-age` |
| 7 | `GET /nginx-health` | Nginx liveness | 200, body contains `nginx ok` |
| 8 | `GET /api/info` (run 9x) | Load balancing | `serverId` matches `app-[123]`; console logs rotation |

### 11.3 Collection Runner

1. Select request **8. Load balancing burst**.
2. Run with **9 iterations**.
3. Open the Postman Console (`Cmd/Ctrl+Alt+C`) and watch `Handled by: app-1/app-2/app-3`.

### 11.4 Notes

- `_postman_id` is a lab identifier, not a strict UUID; Postman imports it fine.
- If Postman returns `SSL Error: Self-signed certificate`, the SSL verification setting is still ON.
- If every cached call is `MISS`, confirm you are calling exactly `/api/cached` and not `/api/cached/...` (the cache location is an exact match).

---

## 12. Command cheat sheet

```bash
# Certificates (once)
./scripts/generate-certs.sh

# Validate compose without starting anything
docker compose config --quiet

# Build and start (run this yourself; images must not be pulled by the assistant)
docker compose up -d --build

# Status and health
docker compose ps

# Logs
docker compose logs -f nginx
docker compose logs -f app1 app2 app3

# Nginx config test inside the running container
docker compose exec nginx nginx -t

# Reload after editing config on the host
docker compose exec nginx nginx -s reload

# Full smoke test
./scripts/smoke-test.sh

# Manual checks
curl -k https://localhost:8443/api/health
curl -k https://localhost:8443/api/info
curl -k -X POST https://localhost:8443/api/echo \
  -H 'Content-Type: application/json' \
  -d '{"name":"Vikas","day":29}'
curl -k -I https://localhost:8443/static/index.html
curl -k -D - -o /dev/null https://localhost:8443/api/cached?demo=manual
curl -k -D - -o /dev/null https://localhost:8443/api/cached?demo=manual
curl -i http://localhost:8080/api/info

# Load balancing rotation
for i in $(seq 1 9); do
  curl -sk https://localhost:8443/api/info | node -e \
    'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>console.log(JSON.parse(d).serverId))'
done | sort | uniq -c

# Stop and remove containers/networks (keeps named volumes)
docker compose down

# Stop and remove everything including cache/log volumes
docker compose down -v
```

### Expected results

| Check | Expected |
|---|---|
| `docker compose ps` | 4 services, all `healthy` |
| `curl -i http://localhost:8080/api/info` | `301` + `Location: https://localhost:8443/api/info` |
| `/api/health` | `200`, `{"status":"ok",...}` |
| 9× `/api/info` | ~3 per backend |
| `/api/echo` POST | `received` equals the sent JSON |
| `/static/index.html` | `Cache-Control: max-age=604800` |
| `/api/cached` twice | `X-Cache-Status: MISS` then `HIT` |
| `/nginx-health` | `200 nginx ok` |
| `/api/info` with `X-Forwarded-For` | `xForwardedFor: "203.0.113.7, <real-peer>"` |

---

## 13. Troubleshooting

| Symptom | Check | Fix |
|---|---|---|
| `nginx` exits immediately | `docker compose logs nginx` | Usually a config typo or missing cert; run `nginx -t` |
| `host not found in upstream "app1"` | `docker compose ps` | Backend not started; fix service name or wait for health |
| `502 Bad Gateway` | `docker compose logs app1` | Node crashed or wrong port |
| `504 Gateway Timeout` | Request took > 30s | Reduce backend latency or raise `proxy_read_timeout` |
| `413 Request Entity Too Large` | Body > 2 MB | Raise `client_max_body_size` |
| Browser warns about certificate | Self-signed cert | Trust the cert or use Postman with SSL verification OFF |
| `X-Cache-Status` missing | Wrong URL / location | Use exactly `/api/cached`; the location is `= /api/cached` |
| Cache always `MISS` | Key changes every request | Remove changing query params; check `proxy_cache_key` |
| Cache always `BYPASS` | Client sends `Cache-Control` | Remove the header or adjust `proxy_cache_bypass` |
| Port 8080/8443 already in use | `lsof -i :8080` / `lsof -i :8443` | Stop the conflicting process or remap ports |
| Healthcheck never passes | `docker compose exec nginx wget -qO- --no-check-certificate https://127.0.0.1/nginx-health` | Check cert mount and `server_name` |
| Backends show `unhealthy` | `docker compose logs app1` | Node not listening on `0.0.0.0:3000` or `/api/health` failing |
| XFF looks wrong | Send a request with a fake header | Nginx appends; inspect the last value, not the first |
| `X-Forwarded-Port` is 443, not 8443 | Host port mapping | Expected; configure the external port explicitly if the app needs it |

---

## 14. Append log

- 2026-11-28 — Initial line-by-line documentation for Compose, Nginx main/site/snippet configs, Node server, Dockerfile, scripts, Postman, commands, and troubleshooting.
- 2026-11-28 — Changed upstream from `least_conn` to default round-robin so backend rotation is deterministic for the demo.
- 2026-11-28 — Changed `/static/` from `alias` to `root /var/www` to avoid `try_files` + `alias` path issues.
- 2026-11-28 — Documented the `add_header` inheritance gotcha and repeated security headers in `/api/cached`.
- TODO: add `limit_req` / `limit_conn` examples and document them here.
- TODO: add a WebSocket location and the required `Upgrade`/`Connection` headers.
- TODO: record real smoke-test output after the user starts the stack.

---

# Manual Run & Terminal Testing Guide

> Appended 2026-11-28. Everything below is meant to be copy-pasted into a terminal.

## 1. Open a terminal in the lab directory

```bash
cd /Users/vikasarya/EndRevist/systemDesign/day29_reverseAndForwaredProxies
```

Confirm you are in the right place:

```bash
pwd
ls
```

You should see `docker-compose.yml`, `backend/`, `nginx/`, `scripts/`, `postman/`, and the three `.md` files.

---

## 2. Generate the TLS certificate (only if missing)

```bash
ls -l nginx/certs
```

If `server.crt` and `server.key` are missing:

```bash
./scripts/generate-certs.sh
```

Verify the certificate:

```bash
openssl x509 -in nginx/certs/server.crt -noout -subject -dates -ext subjectAltName
```

Expected:

```
subject=C=IN, ST=Karnataka, L=Bengaluru, O=Day29 Lab, OU=Learning, CN=localhost
notBefore=...
notAfter=...
X509v3 Subject Alternative Name:
    DNS:localhost, IP Address:127.0.0.1
```

The private key must be `600`:

```bash
ls -l nginx/certs/server.key
```

---

## 3. Start the stack

> Run this yourself. It builds the Node images and uses the Nginx image via Compose.

```bash
docker compose up -d --build
```

What the flags mean:

| Flag | Meaning |
|---|---|
| `up` | Create and start the services |
| `-d` | Detached mode (return to the shell) |
| `--build` | Rebuild the backend image before starting |

Check status:

```bash
docker compose ps
```

Expected:

```
NAME                 IMAGE               STATUS
day29-proxy-app1-1   day29-proxy-app1    Up (healthy)
day29-proxy-app2-1   day29-proxy-app2    Up (healthy)
day29-proxy-app3-1   day29-proxy-app3    Up (healthy)
day29-proxy-nginx-1  nginx:1.27-alpine   Up (healthy)
```

If a service is `starting`, wait a few seconds and run `docker compose ps` again.

Watch startup logs:

```bash
docker compose logs -f nginx
```

Press `Ctrl+C` to stop following logs (the containers keep running).

If Nginx is unhealthy, read the error log:

```bash
docker compose logs --tail=100 nginx
```

---

## 4. Test 1 — Nginx health endpoint

```bash
curl -k https://localhost:8443/nginx-health
```

Expected:

```
nginx ok
```

Why `-k`: the certificate is self-signed, so curl would otherwise reject it. `-k` disables certificate verification **for this command only**.

Check the status code and headers too:

```bash
curl -k -i https://localhost:8443/nginx-health
```

Expected first line:

```
HTTP/2 200
```

---

## 5. Test 2 — HTTP to HTTPS redirect

```bash
curl -i http://localhost:8080/api/info
```

Expected:

```
HTTP/1.1 301 Moved Permanently
Location: https://localhost:8443/api/info
```

Follow the redirect automatically:

```bash
curl -k -L http://localhost:8080/api/info
```

Expected: JSON from one of the backends.

---

## 6. Test 3 — API health through the proxy

```bash
curl -k https://localhost:8443/api/health
```

Expected:

```json
{
  "status": "ok",
  "serverId": "app-1",
  "uptimeSeconds": 12
}
```

`serverId` may be `app-1`, `app-2`, or `app-3` because the request goes through the load balancer.

Pretty-print with `jq` if installed:

```bash
curl -k https://localhost:8443/api/health | jq
```

If `jq` is not installed, use Node:

```bash
curl -k https://localhost:8443/api/health | node -e \
  'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>console.log(JSON.stringify(JSON.parse(d),null,2)))'
```

---

## 7. Test 4 — Load balancing across app-1, app-2, app-3

Send 9 requests and count which backend handled each:

```bash
for i in $(seq 1 9); do
  curl -sk https://localhost:8443/api/info \
    | node -e 'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>console.log(JSON.parse(d).serverId))'
done | sort | uniq -c
```

Expected (round-robin):

```
   3 app-1
   3 app-2
   3 app-3
```

With `jq`:

```bash
for i in $(seq 1 9); do
  curl -sk https://localhost:8443/api/info | jq -r .serverId
done | sort | uniq -c
```

If the counts are uneven, run 30 requests instead of 9:

```bash
for i in $(seq 1 30); do
  curl -sk https://localhost:8443/api/info \
    | node -e 'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>console.log(JSON.parse(d).serverId))'
done | sort | uniq -c
```

Watch the rotation live in the Nginx access log:

```bash
docker compose exec nginx tail -f /var/log/nginx/access.log
```

Each line ends with `upstream=<ip>:3000 cache=... rt=... urt=...`.

---

## 8. Test 5 — Client IP and X-Forwarded headers

Normal request:

```bash
curl -sk https://localhost:8443/api/info \
  | node -e '
      let d="";
      process.stdin.on("data", c => d += c);
      process.stdin.on("end", () => {
        const b = JSON.parse(d);
        console.log(JSON.stringify({
          serverId: b.serverId,
          clientIp: b.clientIp,
          clientPort: b.clientPort,
          xRealIp: b.xRealIp,
          xForwardedFor: b.xForwardedFor,
          xForwardedProto: b.xForwardedProto,
          xForwardedHost: b.xForwardedHost,
          xForwardedPort: b.xForwardedPort
        }, null, 2));
      });
    '
```

Expected shape:

```json
{
  "serverId": "app-2",
  "clientIp": "::ffff:172.18.0.5",
  "clientPort": 43210,
  "xRealIp": "172.18.0.1",
  "xForwardedFor": "172.18.0.1",
  "xForwardedProto": "https",
  "xForwardedHost": "localhost",
  "xForwardedPort": "443"
}
```

What this proves:

| Field | Meaning |
|---|---|
| `clientIp` | The TCP peer Node sees. This is the **Nginx container IP**, not your laptop. |
| `xRealIp` | `$remote_addr` as seen by Nginx (usually the Docker gateway / host). |
| `xForwardedFor` | The chain Nginx built. |
| `xForwardedProto` | `https`, so the backend knows TLS ended at the proxy. |
| `xForwardedPort` | `443` (container port), not `8443` (host port). |

Now simulate an upstream proxy and confirm Nginx appends the real peer:

```bash
curl -sk -H 'X-Forwarded-For: 203.0.113.7' https://localhost:8443/api/info \
  | node -e '
      let d="";
      process.stdin.on("data", c => d += c);
      process.stdin.on("end", () => {
        const b = JSON.parse(d);
        console.log("xForwardedFor:", b.xForwardedFor);
        console.log("xRealIp:      ", b.xRealIp);
        console.log("clientIp:     ", b.clientIp);
      });
    '
```

Expected:

```
xForwardedFor: 203.0.113.7, 172.18.0.1
xRealIp:       172.18.0.1
clientIp:      ::ffff:172.18.0.5
```

Key lesson: the client-supplied `203.0.113.7` is preserved, and Nginx appended the real peer. Never trust the leftmost value in production; trust only the values added by proxies you control.

---

## 9. Test 6 — GET echo

```bash
curl -sk 'https://localhost:8443/api/echo?hello=world&day=29'
```

Expected (trimmed):

```json
{
  "message": "GET echo",
  "serverId": "app-3",
  "path": "/api/echo",
  "query": {
    "hello": "world",
    "day": "29"
  }
}
```

---

## 10. Test 7 — POST JSON through the proxy

```bash
curl -sk -X POST https://localhost:8443/api/echo \
  -H 'Content-Type: application/json' \
  -d '{"name":"Vikas","topic":"reverse proxy","day":29}'
```

Expected (trimmed):

```json
{
  "message": "POST echo",
  "contentType": "application/json",
  "received": {
    "name": "Vikas",
    "topic": "reverse proxy",
    "day": 29
  },
  "bodyBytes": 51
}
```

This proves Nginx forwarded the method, body, and `Content-Type` unchanged.

---

## 11. Test 8 — Invalid JSON returns 400

```bash
curl -sk -i -X POST https://localhost:8443/api/echo \
  -H 'Content-Type: application/json' \
  -d '{"broken":'
```

Expected:

```
HTTP/2 400
...
{
  "error": "Unexpected end of JSON input",
  "serverId": "app-1"
}
```

---

## 12. Test 9 — Static asset cache headers

```bash
curl -k -I https://localhost:8443/static/index.html
```

Expected:

```
HTTP/2 200
content-type: text/html
cache-control: max-age=604800
expires: <date ~7 days ahead>
```

The browser caches the file for 7 days. Verify the body is served by Nginx, not Node:

```bash
curl -sk https://localhost:8443/static/index.html | head -n 15
```

Open it in a browser:

```bash
open https://localhost:8443/static/index.html
```

The browser will warn about the self-signed certificate. Choose **Advanced → Proceed** for this local lab.

---

## 13. Test 10 — Proxy cache MISS then HIT

Use one URL variable so both calls share the same cache key:

```bash
CACHE_URL="https://localhost:8443/api/cached?demo=$(date +%s)"
echo "URL: $CACHE_URL"
```

First call (expected `MISS`):

```bash
curl -sk -D - -o /dev/null "$CACHE_URL" | grep -i '^x-cache-status'
```

Second call within 30 seconds (expected `HIT`):

```bash
curl -sk -D - -o /dev/null "$CACHE_URL" | grep -i '^x-cache-status'
```

Expected output:

```
x-cache-status: MISS
x-cache-status: HIT
```

Inspect the cached body and headers together:

```bash
curl -sk -i "$CACHE_URL"
```

The body contains `generatedAt` from the backend. On a `HIT`, that timestamp stays the same because Node is not called again.

Wait 31 seconds and call again:

```bash
sleep 31
curl -sk -D - -o /dev/null "$CACHE_URL" | grep -i '^x-cache-status'
```

Expected: `EXPIRED` (then a fresh response is fetched and stored).

---

## 14. Test 11 — Cache bypass with Cache-Control

```bash
CACHE_URL="https://localhost:8443/api/cached?demo=bypass"
curl -sk -H 'Cache-Control: no-cache' -D - -o /dev/null "$CACHE_URL" \
  | grep -i '^x-cache-status'
```

Expected:

```
x-cache-status: BYPASS
```

`proxy_cache_bypass $http_cache_control` skips the cache lookup whenever the client sends a `Cache-Control` header.

---

## 15. Test 12 — Slow backend

```bash
time curl -sk 'https://localhost:8443/api/slow?ms=2000'
```

Expected: about 2 seconds, then JSON with `"message": "slept 2000ms"`.

The maximum delay is clamped to 10 seconds by `server.js`, which is below the 30-second `proxy_read_timeout`. To experiment with a 504, temporarily change the clamp in `backend/server.js` (or stop all backends for a 502), then rebuild:

```bash
docker compose up -d --build app1
```

---

## 16. Test 13 — Backend failure and recovery

Stop one backend:

```bash
docker compose stop app1
```

Send 6 requests:

```bash
for i in $(seq 1 6); do
  curl -sk https://localhost:8443/api/info \
    | node -e 'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>console.log(JSON.parse(d).serverId))'
done | sort | uniq -c
```

Expected: only `app-2` and `app-3` appear.

```bash
docker compose ps
```

Expected: `app1` is `exited`; `nginx`, `app2`, `app3` remain healthy.

Restart it:

```bash
docker compose start app1
```

Wait for health, then confirm all three are back:

```bash
docker compose ps
for i in $(seq 1 9); do
  curl -sk https://localhost:8443/api/info \
    | node -e 'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>console.log(JSON.parse(d).serverId))'
done | sort | uniq -c
```

---

## 17. Test 14 — 404 from the backend

```bash
curl -sk -i https://localhost:8443/does-not-exist
```

Expected:

```
HTTP/2 404
...
{
  "error": "not found",
  "path": "/does-not-exist",
  "serverId": "app-2"
}
```

---

## 18. Test 15 — gzip compression

```bash
curl -sk -H 'Accept-Encoding: gzip' -D - -o /dev/null \
  https://localhost:8443/api/info | grep -i '^content-encoding'
```

Expected (the `/api/info` body is large enough):

```
content-encoding: gzip
```

`/api/health` is tiny, so it is intentionally not compressed (`gzip_min_length 1024`).

---

## 19. Test 16 — Inspect logs

Follow the Nginx access log:

```bash
docker compose exec nginx tail -f /var/log/nginx/access.log
```

Example line:

```
172.18.0.1 - - [28/Nov/2026:12:00:00 +0000] "GET /api/info HTTP/2.0" 200 1234 "-" "curl/8.7.1" "203.0.113.7" upstream=172.18.0.3:3000 cache=- rt=0.002 urt=0.001
```

Fields to notice: `upstream=...` (which backend), `cache=...`, `rt` (total), `urt` (upstream).

Follow one backend's logs:

```bash
docker compose logs -f app1
```

Expected: one JSON line per request with `serverId`, `path`, `clientIp`, `xForwardedFor`.

Follow all services:

```bash
docker compose logs -f
```

Press `Ctrl+C` to stop following.

---

## 20. Test 17 — Validate and reload Nginx

Validate the config inside the running container:

```bash
docker compose exec nginx nginx -t
```

Expected:

```
nginx: the configuration file /etc/nginx/nginx.conf syntax is ok
nginx: configuration file /etc/nginx/nginx.conf test is successful
```

Reload without downtime after editing files on the host:

```bash
docker compose exec nginx nginx -s reload
```

---

## 21. Test 18 — Run the smoke-test script

```bash
chmod +x scripts/smoke-test.sh
./scripts/smoke-test.sh
```

Expected sections:

```
== 1. HTTP -> HTTPS redirect ==
http://localhost:8080/api/info -> 301 https://localhost:8443/api/info

== 2. Health through HTTPS ==
ok

== 3. Load balancing (9 requests) ==
   3 app-1
   3 app-2
   3 app-3

== 4. Client IP preservation ==
{ ... }

== 5. POST /api/echo ==
{ ... }

== 6. Static asset cache headers ==
HTTP/2 200
cache-control: max-age=604800
...

== 7. Proxy cache MISS then HIT ==
first:  x-cache-status: MISS
second: x-cache-status: HIT
```

Override the base URL if you remapped ports:

```bash
BASE=https://localhost:9443 ./scripts/smoke-test.sh
```

---

## 22. Test 19 — Postman manually

1. Open Postman.
2. **Import** → select `postman/Day29-Proxy.postman_collection.json`.
3. Import `postman/Day29-Proxy.postman_environment.json` and select the environment, or edit the collection variable `baseUrl` to `https://localhost:8443`.
4. **Settings → General → SSL certificate verification → OFF** (required for the self-signed cert).
5. Run requests 1–8 in order.
6. Run request 5 (`Cached endpoint`) twice; the second response header should be `X-Cache-Status: HIT`.
7. Select request 8 (`Load balancing burst`) → **Run** → **9 iterations** → open the Postman Console to watch `Handled by: app-1/app-2/app-3`.

---

## 23. Test 20 — Certificate inspection

```bash
openssl s_client -connect localhost:8443 -servername localhost </dev/null 2>/dev/null \
  | openssl x509 -noout -subject -dates -ext subjectAltName
```

Expected SAN:

```
X509v3 Subject Alternative Name:
    DNS:localhost, IP Address:127.0.0.1
```

Check the negotiated protocol and cipher:

```bash
openssl s_client -connect localhost:8443 -servername localhost </dev/null 2>/dev/null \
  | grep -E 'Protocol|Cipher'
```

---

## 24. Stop and clean up

Stop containers but keep the named volumes (cache/logs):

```bash
docker compose down
```

Stop and delete the cache/log volumes too:

```bash
docker compose down -v
```

Remove the built backend images as well:

```bash
docker compose down --rmi local -v
```

---

## 25. One-shot copy-paste test block

Use this after `docker compose up -d --build`:

```bash
set -e
BASE="https://localhost:8443"

echo "1) nginx health"
curl -sk "$BASE/nginx-health"; echo

echo "2) redirect"
curl -s -o /dev/null -w "%{http_code} %{redirect_url}\n" http://localhost:8080/api/info

echo "3) api health"
curl -sk "$BASE/api/health"; echo

echo "4) load balancing"
for i in $(seq 1 9); do
  curl -sk "$BASE/api/info" \
    | node -e 'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>console.log(JSON.parse(d).serverId))'
done | sort | uniq -c

echo "5) client IP headers"
curl -sk -H 'X-Forwarded-For: 203.0.113.7' "$BASE/api/info" \
  | node -e 'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>{const b=JSON.parse(d);console.log(JSON.stringify({serverId:b.serverId,clientIp:b.clientIp,xRealIp:b.xRealIp,xForwardedFor:b.xForwardedFor,xForwardedProto:b.xForwardedProto,xForwardedPort:b.xForwardedPort},null,2))})'

echo "6) POST echo"
curl -sk -X POST "$BASE/api/echo" \
  -H 'Content-Type: application/json' \
  -d '{"name":"Vikas","day":29}'; echo

echo "7) static headers"
curl -sk -I "$BASE/static/index.html" | grep -Ei '^(HTTP/|cache-control:|expires:|content-type:)'

echo "8) proxy cache"
CACHE_URL="$BASE/api/cached?demo=$(date +%s)"
curl -sk -D - -o /dev/null "$CACHE_URL" | grep -i '^x-cache-status'
curl -sk -D - -o /dev/null "$CACHE_URL" | grep -i '^x-cache-status'

echo "All manual checks completed."
```

---

## 26. Quick troubleshooting commands

```bash
# What is running?
docker compose ps

# Is a port already in use?
lsof -nP -iTCP:8080 -sTCP:LISTEN
lsof -nP -iTCP:8443 -sTCP:LISTEN

# Container health status
docker inspect --format '{{.State.Health.Status}}' "$(docker compose ps -q nginx)"
docker inspect --format '{{.State.Health.Status}}' "$(docker compose ps -q app1)"

# Nginx errors
docker compose logs --tail=100 nginx

# Backend errors
docker compose logs --tail=100 app1 app2 app3

# Validate config inside the container
docker compose exec nginx nginx -t

# Inspect the cache volume
docker compose exec nginx ls -la /var/cache/nginx/day29

# Inspect access log lines
docker compose exec nginx tail -n 30 /var/log/nginx/access.log

# Rebuild only one backend after editing server.js
docker compose up -d --build app1

# Restart everything
docker compose restart
```

Common fixes:

| Problem | Fix |
|---|---|
| `port is already allocated` | Stop the process using 8080/8443 or change the host ports in `docker-compose.yml` |
| `nginx: [emerg] cannot load certificate` | Run `./scripts/generate-certs.sh` and confirm the `./nginx/certs` mount |
| `host not found in upstream` | `docker compose ps`; ensure app1/app2/app3 are healthy |
| `502` after starting | Wait for backend health; check `docker compose logs app1` |
| Browser certificate warning | Expected with a self-signed cert; use `curl -k` or proceed manually |
| Postman SSL error | Turn OFF SSL certificate verification |
| Cache always `MISS` | Use the same URL/key; `/api/cached` is an exact-match location |
| Cache always `BYPASS` | Remove the client `Cache-Control` header |
| `X-Forwarded-Port` is 443 | Expected: the host mapping is 8443 → container 443 |

---

## 27. Manual run checklist

- [ ] Certificate exists and key is `600`.
- [ ] `docker compose config --quiet` passes.
- [ ] `docker compose up -d --build` completes.
- [ ] `docker compose ps` shows 4 healthy services.
- [ ] `/nginx-health` returns `nginx ok`.
- [ ] HTTP 8080 redirects to HTTPS 8443.
- [ ] `/api/health` returns 200.
- [ ] 9 requests rotate across app-1/app-2/app-3.
- [ ] `/api/info` shows `xRealIp`, `xForwardedFor`, `xForwardedProto`.
- [ ] POST `/api/echo` echoes the JSON body.
- [ ] `/static/index.html` has `Cache-Control: max-age=604800`.
- [ ] `/api/cached` goes `MISS` → `HIT`.
- [ ] `Cache-Control: no-cache` produces `BYPASS`.
- [ ] Stopping `app1` does not break the site.
- [ ] `./scripts/smoke-test.sh` completes without errors.
- [ ] Postman collection runs green.
- [ ] `docker compose down` leaves no containers.

---

## 28. Appended log

- 2026-11-28 — Added the manual run and terminal testing guide: startup, health, redirect, load balancing, XFF, GET/POST, static cache, proxy cache, bypass, slow backend, backend failure/recovery, 404, gzip, logs, config validation/reload, smoke test, Postman, certificate inspection, cleanup, one-shot block, troubleshooting, checklist.
- 2026-11-28 — Smoke test passed end-to-end: redirect 301, health ok, load balancing 3/3/3, XFF `203.0.113.7, 192.168.65.1`, POST echoed, static `max-age=604800`, cache `MISS` then `HIT`.
- 2026-11-28 — Note: `postman/Day29-Proxy.postman_collection.json` is a Postman data file, not an executable. Running it directly gives `zsh: permission denied`. Import it in Postman (SSL verification OFF) or run it with Newman.

## 29. Appended note — running the Postman collection

The `.json` file is **not a shell script**. Do not run it directly in the terminal.

### Postman UI (recommended)

1. Open Postman.
2. **Import** → **File** → select `postman/Day29-Proxy.postman_collection.json`.
3. Import `postman/Day29-Proxy.postman_environment.json` and select it, or set the collection variable `baseUrl` to `https://localhost:8443`.
4. **Settings → General → SSL certificate verification → OFF**.
5. Run requests 1–8; run request 5 twice for `MISS` → `HIT`, and request 8 with the Collection Runner (9 iterations) for load balancing.

### Terminal-only alternative (optional)

Requires Newman (Postman's CLI):

```bash
npx newman run postman/Day29-Proxy.postman_collection.json --insecure
```

`--insecure` is the Newman equivalent of `curl -k` and is required for the self-signed certificate.

---

# 30. Swagger UI + step-by-step API logs

> Appended 2026-11-28. This section documents the Swagger UI, the request lifecycle logging, and the complete code map.

## 30.1 What was added

| File | Purpose |
|---|---|
| `nginx/docs/index.html` | Swagger UI page served by Nginx at `/docs/` |
| `nginx/docs/openapi.json` | OpenAPI 3.0.3 spec for every API endpoint |
| `nginx/conf.d/default.conf` | New `location = /docs` and `location /docs/` blocks |
| `docker-compose.yml` | Mounts `nginx/docs` and sets `LOG_LEVEL` / `LOG_BODY` |
| `nginx/nginx.conf` | Adds `req=$request_id` and upstream timing to the access log |
| `nginx/snippets/proxy_headers.conf` | Adds `X-Request-ID $request_id` to upstream requests |
| `backend/server.js` | Structured step logs for the full request lifecycle |
| `nginx/static/index.html` | Link to the Swagger UI |
| `nginx/static/style.css` | Styling for the Swagger link |

The Swagger UI assets are loaded from jsDelivr (`swagger-ui-dist@5`). The browser needs internet access for the UI assets only; the API itself and the OpenAPI JSON are served locally by Nginx.

## 30.2 Run the updated stack

The stack is already running from before. Recreate it so the new mount, config, and code are picked up:

```bash
docker compose up -d --build
```

Check:

```bash
docker compose ps
docker compose exec nginx nginx -t
```

Expected:

```
day29-proxy-app1-1   Up (healthy)
day29-proxy-app2-1   Up (healthy)
day29-proxy-app3-1   Up (healthy)
day29-proxy-nginx-1  Up (healthy)
nginx: configuration file /etc/nginx/nginx.conf test is successful
```

If you only changed the Node code:

```bash
docker compose up -d --build app1 app2 app3
```

If you only changed the Nginx files:

```bash
docker compose up -d nginx
```

`docker compose up -d nginx` is needed after adding the new `./nginx/docs` volume; a plain `nginx -s reload` cannot add a mount.

## 30.3 Open Swagger UI

Open:

```
https://localhost:8443/docs/
```

Steps:

1. The browser warns about the self-signed certificate. Choose **Advanced → Proceed to localhost (unsafe)** for this local lab.
2. Swagger UI loads the spec from `https://localhost:8443/docs/openapi.json`.
3. Pick an endpoint, click **Try it out**, fill parameters, click **Execute**.
4. Requests go to the same origin, so they pass through Nginx TLS termination, load balancing, caching, and X-Forwarded headers. No CORS configuration is needed.

Direct links:

| URL | Content |
|---|---|
| `https://localhost:8443/docs/` | Swagger UI |
| `https://localhost:8443/docs/openapi.json` | Raw OpenAPI spec |
| `https://localhost:8443/static/index.html` | Demo page with a Swagger link |

### Suggested Swagger test order

| Step | Endpoint | What to observe |
|---|---|---|
| 1 | `GET /api/health` | 200, `status: ok`, `X-Backend-Server` header |
| 2 | `GET /api/info` | Repeat several times; `serverId` rotates app-1/app-2/app-3 |
| 3 | `GET /api/info` with `X-Forwarded-For: 203.0.113.7` | `xForwardedFor` contains the spoofed value plus the real peer |
| 4 | `GET /api/echo?hello=world&day=29` | `query` echoed |
| 5 | `POST /api/echo` with the JSON body | `received` echoes the body, `contentType` is JSON |
| 6 | `GET /api/cached?demo=swagger` twice | First `X-Cache-Status: MISS`, second `HIT` |
| 7 | `GET /api/slow?ms=2000` | Response after ~2 seconds |
| 8 | `GET /nginx-health` | `nginx ok` (served by Nginx, not Node) |

### Why Swagger works through the proxy

- `servers: [{ "url": "/" }]` in `openapi.json` makes every "Try it out" request relative to the current origin.
- The UI is served at `/docs/`, so the origin is `https://localhost:8443`.
- `/api/...` requests hit the Nginx `location /api/` and are proxied to the Node pool.
- `X-Cache-Status`, `X-Backend-Server`, and `X-Request-ID` are visible in the Swagger response headers.

## 30.4 Step-by-step logs

There are two log layers. Use the request id to correlate them.

### Node backend steps

Follow all backend logs:

```bash
docker compose logs -f app1 app2 app3
```

Each API call emits structured JSON lines with these steps:

| Step | When | Key fields |
|---|---|---|
| `request.received` | As soon as Node receives the request | `requestId`, `serverId`, `method`, `path`, `query`, `clientIp`, `xRealIp`, `xForwardedFor`, `xForwardedProto`, `contentLength` |
| `route.matched` | After the route is selected | `requestId`, `route` (`health`, `info`, `echo.get`, `echo.post`, `cached`, `slow`, `root`, `not_found`) |
| `body.received` | After a POST body is fully read | `requestId`, `bodyBytes`, `contentType`, optional `body` (truncated to 1000 chars) |
| `slow.wait` | Before sleeping in `/api/slow` | `requestId`, `delayMs` |
| `response.sent` | When the response is written | `requestId`, `serverId`, `status`, `bytes` |
| `request.completed` | When the response is flushed | `requestId`, `serverId`, `method`, `path`, `status`, `durationMs` |
| `body.rejected` | Invalid JSON or oversized body | `requestId`, `error` |

Example `GET /api/info`:

```json
{"ts":"2026-11-28T12:00:00.000Z","level":"info","step":"request.received","requestId":"0f8fad5bd9cb469fa16570867728950e","serverId":"app-2","method":"GET","path":"/api/info","query":{},"clientIp":"172.22.0.5","clientPort":43210,"xRealIp":"192.168.65.1","xForwardedFor":"192.168.65.1","xForwardedProto":"https","xForwardedHost":"localhost","xForwardedPort":"443","contentType":null,"contentLength":null,"userAgent":"curl/8.7.1"}
{"ts":"2026-11-28T12:00:00.001Z","level":"info","step":"route.matched","requestId":"0f8fad5bd9cb469fa16570867728950e","route":"info"}
{"ts":"2026-11-28T12:00:00.002Z","level":"info","step":"response.sent","requestId":"0f8fad5bd9cb469fa16570867728950e","serverId":"app-2","status":200,"bytes":1234}
{"ts":"2026-11-28T12:00:00.002Z","level":"info","step":"request.completed","requestId":"0f8fad5bd9cb469fa16570867728950e","serverId":"app-2","method":"GET","path":"/api/info","status":200,"durationMs":2}
```

Example `POST /api/echo` adds the body step:

```json
{"step":"body.received","requestId":"...","serverId":"app-1","bodyBytes":51,"contentType":"application/json","body":"{\"name\":\"Vikas\",\"topic\":\"reverse proxy\",\"day\":29}"}
```

### Nginx access log

Follow the edge log:

```bash
docker compose exec nginx tail -f /var/log/nginx/access.log
```

The format now includes:

| Field | Meaning |
|---|---|
| `req=$request_id` | Nginx request id, forwarded as `X-Request-ID` |
| `upstream=$upstream_addr` | Backend IP:port that served the request |
| `cache=$upstream_cache_status` | `MISS`, `HIT`, `BYPASS`, `EXPIRED`, etc. |
| `rt=$request_time` | Total Nginx request time |
| `uct=$upstream_connect_time` | Time to connect to the backend |
| `uht=$upstream_header_time` | Time until the backend response headers |
| `urt=$upstream_response_time` | Total backend response time |

Example:

```
192.168.65.1 - - [28/Nov/2026:12:00:00 +0000] "GET /api/info HTTP/2.0" 200 1234 "-" "curl/8.7.1" "192.168.65.1" req=0f8fad5bd9cb469fa16570867728950e upstream=172.22.0.3:3000 cache=- rt=0.002 uct=0.000 uht=0.001 urt=0.001
```

### Correlate one request end to end

Get the request id from the response headers:

```bash
curl -sk -D - -o /dev/null https://localhost:8443/api/info | grep -i x-request-id
```

Use that id to search both layers:

```bash
docker compose logs app1 app2 app3 | grep 0f8fad5bd9cb469fa16570867728950e
docker compose logs nginx | grep 0f8fad5bd9cb469fa16570867728950e
```

Expected: the same id appears in the Nginx access line and in all Node step lines for that request.

### Log levels and body logging

`LOG_LEVEL` controls verbosity:

| Value | Shows |
|---|---|
| `debug` | Everything, including `/api/health` probes from Docker |
| `info` (default) | All API calls, no health-probe noise |
| `warn` | Only warnings and errors |
| `error` | Only errors |

`LOG_BODY=true` includes up to 1000 characters of the POST body. It is enabled in the Compose defaults for this lab. Disable it in production.

Change levels without editing the file:

```bash
LOG_LEVEL=debug LOG_BODY=true docker compose up -d app1 app2 app3
```

Return to defaults:

```bash
docker compose up -d app1 app2 app3
```

Watch debug health probes:

```bash
LOG_LEVEL=debug docker compose up -d app1 app2 app3
docker compose logs -f app1
```

## 30.5 Complete code map

```
day29_reverseAndForwaredProxies/
├── docker-compose.yml
│   ├── app1 / app2 / app3: node:22-alpine, SERVER_ID, LOG_LEVEL, LOG_BODY
│   ├── nginx: ports 8080/8443, config/docs/static/certs mounts, cache/log volumes
│   └── healthchecks + depends_on
├── backend/
│   ├── Dockerfile                  # node:22-alpine, non-root node user
│   └── server.js                   # all endpoints + step logging
├── nginx/
│   ├── nginx.conf                  # worker settings, log format, gzip, cache zone
│   ├── conf.d/default.conf         # upstream, HTTP redirect, HTTPS, /docs, /static, /api
│   ├── snippets/proxy_headers.conf # X-Real-IP, XFF, X-Forwarded-*, X-Request-ID, timeouts
│   ├── docs/
│   │   ├── index.html              # Swagger UI
│   │   └── openapi.json            # OpenAPI 3.0.3 spec
│   ├── static/
│   │   ├── index.html              # browser demo + Swagger link
│   │   ├── style.css               # demo styling
│   │   └── app.js                  # fetch demo buttons
│   └── certs/
│       ├── server.crt              # self-signed cert (gitignored)
│       └── server.key              # private key (gitignored)
├── scripts/
│   ├── generate-certs.sh
│   └── smoke-test.sh
├── postman/
│   ├── Day29-Proxy.postman_collection.json
│   └── Day29-Proxy.postman_environment.json
├── problem.md
├── learn.md
└── config.md
```

### Backend endpoints

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/health` | Liveness; Docker/Nginx checks |
| GET | `/api/info` | Backend id + all forwarded headers |
| GET | `/api/echo` | Echo query string |
| POST | `/api/echo` | Echo JSON/text body |
| GET | `/api/cached` | Nginx-cached response (30s) |
| GET | `/api/slow?ms=` | Delay 0-10000ms |
| GET | `/` | Small HTML page |
| any | anything else | 404 JSON |

### Nginx endpoints

| Path | Served by | Purpose |
|---|---|---|
| `/nginx-health` | Nginx | Liveness, no upstream |
| `/docs/` | Nginx static | Swagger UI |
| `/docs/openapi.json` | Nginx static | OpenAPI spec |
| `/static/` | Nginx static | Demo page/assets, 7-day browser cache |
| `/api/cached` | Nginx cache + Node | Cached API, 30s TTL |
| `/api/` | Node pool | Uncached API, round-robin |
| `/` | Node pool | HTML/404 |
| `http://:8080/*` | Nginx | 301 redirect to `https://:8443` |

## 30.6 Validation performed

```bash
node --check backend/server.js          # server.js syntax OK
node -e 'JSON.parse(...)'                # openapi.json OK
docker compose config --quiet            # compose config OK
docker run ... nginx:1.27-alpine nginx -t # nginx config OK
```

## 30.7 Troubleshooting Swagger and logs

| Symptom | Cause | Fix |
|---|---|---|
| `/docs/` returns 404 | `nginx/docs` not mounted, or Nginx not recreated | `docker compose up -d nginx`; check `docker compose exec nginx ls /var/www/docs` |
| Swagger UI blank | CDN blocked / offline | Allow `cdn.jsdelivr.net`, or vendor `swagger-ui-dist` locally |
| "Try it out" fails with certificate error | Self-signed cert not accepted | Open `https://localhost:8443/docs/` first and accept the warning |
| "Try it out" hits the wrong host | Spec `servers` edited incorrectly | Keep `"url": "/"` |
| No `X-Request-ID` in Node logs | Apps not rebuilt with the new `server.js` | `docker compose up -d --build app1 app2 app3` |
| Nginx log shows `req=-` | Nginx not recreated with the new config | `docker compose up -d nginx` |
| No health logs | `LOG_LEVEL=info` suppresses debug health probes | Use `LOG_LEVEL=debug` |
| Logs have no body | `LOG_BODY=false` | Set `LOG_BODY=true` and recreate the apps |
| Request id differs between Nginx and Node | Nginx not sending `X-Request-ID` | Ensure `proxy_set_header X-Request-ID $request_id;` is in the snippet and Nginx was recreated |

## 30.8 Appended log

- 2026-11-28 — Added Swagger UI at `/docs/`, OpenAPI spec, `/docs` Nginx locations, docs volume mount, `X-Request-ID` propagation, Nginx request-id/upstream timing log fields, and structured Node step logs (`request.received`, `route.matched`, `body.received`, `slow.wait`, `response.sent`, `request.completed`, `body.rejected`). Validated server.js syntax, OpenAPI JSON, Compose config, and Nginx config.
