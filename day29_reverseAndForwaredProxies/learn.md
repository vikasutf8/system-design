# Learn — Forward Proxy vs Reverse Proxy

> **Rule for this file: APPEND ONLY.** Never overwrite. Add new learnings under a dated heading at the bottom.

---

## 1. What is a proxy?

A proxy is an intermediary that forwards traffic between two parties.

```
Without proxy:   A  ─────────────────────────────►  B
With proxy:      A  ───────►  Proxy  ───────►  B
```

Two directions matter:

- **Forward proxy** — sits in front of **clients** (outbound traffic).
- **Reverse proxy** — sits in front of **servers** (inbound traffic).

Same technology, opposite point of view. Nginx, Envoy, HAProxy, Squid, and Cloudflare can play either role depending on configuration.

---

## 2. Forward proxy

### 2.1 What it is

The client is **configured** to send requests to the proxy. The proxy then connects to the destination on the client's behalf. The destination server sees the proxy, not the client.

```
                       ┌──────────────────────────────────────┐
                       │              Internet                │
                       │                                      │
  Client A ──┐         │   ┌─────────┐                        │
  Client B ──┼──► Forward Proxy ──►│ example.com            │
  Client C ──┘         │   └─────────┘                        │
                       │        ▲                             │
                       │        │ egress IP is the proxy's   │
                       │        └─ destination sees proxy IP  │
                       └──────────────────────────────────────┘
```

### 2.2 How clients use it

- Browser/OS proxy settings (`HTTP_PROXY`, `HTTPS_PROXY`, PAC files).
- Corporate devices managed by MDM.
- VPN split tunneling.
- Tools like `curl -x http://proxy:3128`.

For HTTPS, the client sends `CONNECT host:443` to the proxy. The proxy opens a TCP tunnel; TLS stays end-to-end. The proxy can see the destination hostname (and SNI) but not the encrypted content unless it performs TLS interception with a trusted internal CA.

### 2.3 Real use cases

| Use case | Why a forward proxy helps |
|---|---|
| Corporate egress control | Allow/deny domains, log outbound traffic, enforce policy |
| Shared NAT / IP allowlisting | Many clients appear as one stable egress IP |
| Web caching for offices | Cache common downloads, save bandwidth |
| Anonymity / geo shifting | Destination sees the proxy's IP, not the user's |
| Security sandboxing | Inspect downloads, block malware domains |
| Scraping / API clients | Rotate egress IPs, centralize retries and rate limits |

### 2.4 Trade-offs

- **Single point of failure** if the proxy is not highly available.
- **TLS interception** requires installing a CA on clients and creates privacy/legal issues.
- **Performance** adds a hop and possibly buffering.
- **Abuse** — open proxies get blocked or exploited.
- **Visibility limits** — with end-to-end TLS, content is encrypted.

### 2.5 Minimal Squid example

```squid
# /etc/squid/squid.conf
http_port 3128
acl allowed_net src 10.0.0.0/8
http_access allow allowed_net
http_access deny all
```

Clients then set `HTTP_PROXY=http://proxy.internal:3128`.

---

## 3. Reverse proxy

### 3.1 What it is

The reverse proxy sits in front of one or more **servers**. Clients think they are talking to the application; in reality they are talking to the proxy, which forwards to backends.

```
                              ┌─────────────────────────────────────┐
                              │           Private network           │
  Client A ──┐                │   ┌─────────┐                       │
  Client B ──┼──► Reverse Proxy ──►│ app-1   │                       │
  Client C ──┘      :443       │   ├─────────┤                       │
                     │        │   │ app-2   │                       │
                     │        │   ├─────────┤                       │
                     │        │   │ app-3   │                       │
                     │        │   └─────────┘                       │
                              └─────────────────────────────────────┘
  Clients only ever see the proxy's IP / certificate / hostname.
```

### 3.2 What a reverse proxy gives you

| Capability | What it means |
|---|---|
| TLS termination | One place for certificates, ciphers, HTTP/2, HSTS |
| Load balancing | Spread requests across healthy backends |
| Caching | Serve static files and cacheable API responses without hitting Node |
| Compression | gzip/brotli once, not in every app |
| Security | Hide topology, enforce headers, rate limits, WAF, IP rules |
| Reliability | Retries, timeouts, passive health checks, stale cache |
| Observability | One access log with upstream, timing, cache status, client IP |
| Deployment | Blue/green, canary, drain backends without DNS changes |
| Protocol handling | HTTP/2 or HTTP/3 at the edge, HTTP/1.1 to old backends |
| Request limits | Body size, header size, timeouts, connection limits |

### 3.3 Real examples

- Nginx / OpenResty
- Envoy (service mesh sidecar and edge)
- HAProxy
- Cloudflare / Fastly / Akamai (CDN + reverse proxy)
- AWS ALB / NLB, GCP Load Balancer, Azure Application Gateway
- Kubernetes Ingress controllers
- API gateways (Kong, Apigee, AWS API Gateway)

### 3.4 Trade-offs

- **Must be highly available** — if the proxy dies, the site dies.
- **Misconfiguration is dangerous** — wrong `X-Forwarded-For` trust, cache poisoning, TLS downgrade.
- **Extra hop** — small latency cost, usually offset by caching and connection reuse.
- **TLS termination means plaintext inside** — use a private network or re-encrypt to backends.
- **Cache correctness** — caching authenticated or personalized responses can leak data.

---

## 4. Forward vs reverse proxy — side by side

| Dimension | Forward proxy | Reverse proxy |
|---|---|---|
| Sits in front of | Clients | Servers |
| Configured by | Client / browser / OS | Server operator |
| Client aware? | Yes | Usually no |
| Hides | Client identity | Backend topology |
| Protects | The client / network egress | The servers / origin |
| Common protocols | HTTP, HTTPS (CONNECT), SOCKS | HTTP, HTTPS, gRPC, WebSocket, TCP/UDP |
| TLS | Often tunnels end-to-end; may intercept | Usually terminates at the proxy |
| Caching | Client-side web cache | Server-side/CDN cache |
| Auth | May authenticate users for egress | May authenticate API clients at ingress |
| Examples | Squid, corporate proxy, VPN egress | Nginx, Envoy, HAProxy, ALB, Cloudflare |
| This lab | Not built | **Built** |

**One-line memory hook:**

- Forward proxy = **client's agent**.
- Reverse proxy = **server's agent**.

---

## 5. Nginx architecture

### 5.1 Master + workers

```
            ┌──────────────────────┐
            │   master (root)      │
            │  - reads config      │
            │  - binds 80/443      │
            │  - manages workers   │
            └──────────┬───────────┘
                       │ fork
        ┌──────────────┼──────────────┐
        ▼              ▼              ▼
   worker 1       worker 2       worker N
   (nginx)        (nginx)        (nginx)
   event loop     event loop     event loop
```

- Master runs as root to bind privileged ports; workers run as `nginx`.
- Workers are event-driven (epoll on Linux, kqueue on macOS) and handle thousands of connections per process.
- `nginx -s reload` starts new workers with the new config, then gracefully drains old workers.
- `worker_processes auto` = one worker per CPU core.

### 5.2 Config hierarchy

```
main context
├── events { ... }
└── http {
    ├── log_format, gzip, proxy_cache_path, ...
    ├── upstream { ... }
    └── server {
        ├── listen 443 ssl;
        ├── ssl_certificate ...
        └── location /api/ { ... }
    }
}
```

- Directives inherit downward unless overridden.
- `location` matching order: exact `=`, prefix `^~`, regex `~`/`~*`, longest prefix.
- `add_header` has a sharp edge: if a `location` declares **any** `add_header`, it stops inheriting the server-level ones.

### 5.3 Useful commands

```bash
nginx -t                      # test config
nginx -s reload               # graceful reload
nginx -s reopen               # reopen log files
docker compose exec nginx nginx -t
docker compose exec nginx nginx -s reload
docker compose logs -f nginx
```

---

## 6. Load balancing

### 6.1 Upstream block

```nginx
upstream node_backend {
    server app1:3000 max_fails=3 fail_timeout=10s;
    server app2:3000 max_fails=3 fail_timeout=10s;
    server app3:3000 max_fails=3 fail_timeout=10s;
    keepalive 32;
}
```

### 6.2 Algorithms

| Algorithm | Directive | Behavior | Good for |
|---|---|---|---|
| Round robin | *(default)* | Rotate through servers | Homogeneous backends, simple demos |
| Least connections | `least_conn;` | Pick fewest active connections | Long-lived or uneven requests |
| IP hash | `ip_hash;` | Same client IP → same backend | Sticky sessions without shared store |
| Generic hash | `hash $key consistent;` | Hash any key, minimal remap | Cache affinity, sharding |
| Random | `random two least_conn;` | Pick randomly / two least loaded | Large pools (open source 1.15+) |

### 6.3 Weights and states

```nginx
upstream node_backend {
    server app1:3000 weight=3;   # ~3x traffic
    server app2:3000 weight=1;
    server app3:3000 backup;     # only used when others fail
    server app4:3000 down;       # administratively disabled
}
```

- `weight` — relative share (round robin and least_conn).
- `backup` — standby server.
- `down` — permanently marked unavailable.
- `max_fails` / `fail_timeout` — passive health: after N failures in the window, skip the server for `fail_timeout`.

### 6.4 Keepalive to upstreams

```nginx
upstream node_backend {
    server app1:3000;
    keepalive 32;
}

location /api/ {
    proxy_http_version 1.1;
    proxy_set_header Connection "";
    proxy_pass http://node_backend;
}
```

Without `proxy_http_version 1.1` and an empty `Connection` header, Nginx opens a new TCP connection per request, which wastes ports and adds latency.

### 6.5 Active health checks

Open-source Nginx only does **passive** checks (based on real request failures). Active probes (`health_check` directive) are an NGINX Plus feature. In this lab:

- Docker healthchecks verify Node processes.
- `max_fails` / `fail_timeout` handle runtime failures.
- `/nginx-health` lets Docker verify Nginx itself.

### 6.6 Retries and timeouts

```nginx
proxy_connect_timeout 5s;
proxy_send_timeout 30s;
proxy_read_timeout 30s;
proxy_next_upstream error timeout http_502 http_503 http_504;
```

- `proxy_next_upstream` retries the next backend on connection/gateway failures.
- **Do not retry non-idempotent POSTs blindly** in real systems; make handlers idempotent or use keys.
- Timeouts protect worker capacity from hung backends.

---

## 7. TLS termination

### 7.1 What "termination" means

```
Client ── TLS ──► Nginx ── HTTP (plaintext) ──► Node
          ▲
          └── certificate lives here
```

Nginx completes the TLS handshake, decrypts the request, and forwards plain HTTP inside the private network. The response is encrypted back to the client.

Alternatives:

| Mode | Description | When to use |
|---|---|---|
| TLS termination | Decrypt at proxy, plaintext to backend | Trusted private network, simplest |
| TLS re-encryption | New TLS connection proxy → backend | Zero-trust / compliance |
| TLS passthrough | Proxy forwards encrypted bytes (SNI routing) | Backend must terminate; L4 proxy |

### 7.2 Certificate basics

- A certificate binds a **hostname** (and optionally IPs) to a public key.
- Browsers validate: chain of trust, expiry, hostname/SAN match, revocation.
- A **self-signed** cert is not trusted by browsers/Postman by default. The lab uses one; disable verification in Postman or import the cert.
- Production: Let's Encrypt (ACME) or a commercial/internal CA.
- Renewal must be automated; expired certs are a classic outage.

Generate a dev cert:

```bash
openssl req -x509 -nodes -newkey rsa:2048 -sha256 -days 365 \
  -keyout server.key -out server.crt \
  -subj "/CN=localhost" \
  -addext "subjectAltName=DNS:localhost,IP:127.0.0.1"
```

### 7.3 Nginx TLS configuration

```nginx
server {
    listen 443 ssl;
    http2 on;
    server_name localhost;

    ssl_certificate     /etc/nginx/certs/server.crt;
    ssl_certificate_key /etc/nginx/certs/server.key;

    ssl_protocols TLSv1.2 TLSv1.3;
    ssl_prefer_server_ciphers off;
    ssl_session_cache shared:SSL:10m;
    ssl_session_timeout 1d;
    ssl_session_tickets off;

    add_header Strict-Transport-Security "max-age=31536000; includeSubDomains" always;
}
```

### 7.4 HTTP → HTTPS redirect

```nginx
server {
    listen 80;
    server_name localhost;

    location /.well-known/acme-challenge/ {
        root /var/www/certbot;
    }

    location / {
        return 301 https://$host:8443$request_uri;
    }
}
```

- Keep the ACME path on HTTP so certificate issuance/renewal works.
- In production on port 443, redirect to `https://$host$request_uri` (no `:8443`).

### 7.5 HSTS

`Strict-Transport-Security` tells browsers to use HTTPS for future requests, even if the user types `http://`.

- Start with a short `max-age` while testing.
- `includeSubDomains` is dangerous if some subdomains are HTTP-only.
- HSTS is ignored over plain HTTP; it must be sent on an HTTPS response.
- Preload lists are effectively permanent; be careful.

### 7.6 TLS checklist

- [ ] TLS 1.2+ only (prefer 1.3).
- [ ] Valid certificate chain and correct SANs.
- [ ] Automated renewal and expiry monitoring.
- [ ] HSTS after confirming HTTPS everywhere.
- [ ] OCSP stapling where supported.
- [ ] Secure cipher policy.
- [ ] HTTP → HTTPS redirect.
- [ ] No mixed content in the app.
- [ ] Private key permissions `600`, never committed.

---

## 8. Caching

There are **two different caches** in this lab. Keep them separate in your head.

### 8.1 Browser cache (static assets)

```nginx
location /static/ {
    root /var/www;
    expires 7d;
}
```

Response headers:

```
Cache-Control: max-age=604800
Expires: <now + 7 days>
```

The browser stores the file and does not ask the server again until it expires (or the user hard-refreshes).

Best practice for static assets: **content-hashed filenames** (`app.3f9c2a.js`) + long `max-age` + `immutable`. Deploying a new build changes the filename, so the cache never serves stale code.

### 8.2 Reverse proxy cache (API responses)

```nginx
proxy_cache_path /var/cache/nginx/day29 levels=1:2
                 keys_zone=day29_cache:10m
                 max_size=100m inactive=60m use_temp_path=off;

location = /api/cached {
    proxy_cache day29_cache;
    proxy_cache_valid 200 30s;
    proxy_cache_key "$scheme$host$request_uri";
    proxy_cache_lock on;
    proxy_cache_use_stale error timeout updating http_500 http_502 http_503 http_504;
    add_header X-Cache-Status $upstream_cache_status always;
    proxy_pass http://node_backend;
}
```

- First request → `MISS`; Nginx stores the response.
- Next request with the same key → `HIT`; Node is not called.
- After 30s → `EXPIRED`; Nginx revalidates/fetches.
- `X-Cache-Status` values: `MISS`, `HIT`, `EXPIRED`, `BYPASS`, `STALE`, `UPDATING`, `REVALIDATED`.

### 8.3 Cache key design

The cache key decides what counts as "the same response".

- Include the path and query string for correctness.
- Include `Host` if multiple domains share the cache.
- Include `Accept-Encoding` if you store compressed variants (Nginx often handles this).
- **Do not** include user-specific cookies unless the response truly varies per user.
- **Never cache** responses with `Set-Cookie`, `Authorization`, or `Cache-Control: private/no-store` unless you fully understand the risk.

### 8.4 Revalidation and staleness

- `ETag` / `Last-Modified` enable conditional requests (`If-None-Match`, `If-Modified-Since`).
- `proxy_cache_revalidate on;` revalidates expired entries instead of refetching fully.
- `proxy_cache_use_stale` serves stale data during backend errors/refresh — a huge availability win.
- `proxy_cache_lock on;` prevents a stampede: only one request populates a missing key.

### 8.5 Invalidation

- TTL (simplest, what this lab uses).
- Versioned URLs (`/static/app.abc123.js`).
- Cache purge (NGINX Plus, third-party module, or CDN API).
- `proxy_cache_bypass` for explicit client bypass (`Cache-Control: no-cache`).

### 8.6 Caching checklist

- [ ] Only cache safe, shareable responses.
- [ ] Set explicit TTLs (`proxy_cache_valid`).
- [ ] Set `Cache-Control` from the backend where possible.
- [ ] Include the right key components.
- [ ] Monitor `X-Cache-Status` hit ratio.
- [ ] Protect authenticated routes from shared caches.
- [ ] Plan invalidation before enabling caching.

---

## 9. X-Forwarded headers and client IP

### 9.1 The headers

| Header | Meaning | Set by |
|---|---|---|
| `X-Forwarded-For` | Comma-separated chain of client/proxy IPs | Each proxy appends |
| `X-Real-IP` | Single immediate client IP | Nginx (`$remote_addr`) |
| `X-Forwarded-Proto` | Original scheme (`http`/`https`) | Edge proxy |
| `X-Forwarded-Host` | Original Host header | Edge proxy |
| `X-Forwarded-Port` | Original port | Edge proxy |
| `Forwarded` | Standardized equivalent (`for=`, `proto=`, `host=`) | Proxies/apps |

Example chain:

```
Client 203.0.113.7
  -> CDN 198.51.100.10
  -> Nginx 10.0.0.5
  -> Node

X-Forwarded-For: 203.0.113.7, 198.51.100.10
X-Real-IP: 198.51.100.10        # Nginx's immediate peer (the CDN)
```

### 9.2 Nginx configuration

```nginx
proxy_set_header Host $host;
proxy_set_header X-Real-IP $remote_addr;
proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
proxy_set_header X-Forwarded-Proto $scheme;
proxy_set_header X-Forwarded-Host $host;
proxy_set_header X-Forwarded-Port $server_port;
```

- `$proxy_add_x_forwarded_for` = existing `X-Forwarded-For` + `, ` + `$remote_addr`.
- A client can send a fake `X-Forwarded-For: 1.2.3.4`; Nginx appends the real peer, so the **rightmost** value added by your proxy is trustworthy.
- If Nginx is the **only** proxy, consider overwriting instead of appending:

```nginx
proxy_set_header X-Forwarded-For $remote_addr;
```

### 9.3 Trust model (critical)

**Never trust `X-Forwarded-For` from the public internet.**

- If the app is directly reachable, an attacker can spoof the header.
- Trust only proxies you control, and only the hops you added.
- Typical rule: take the **rightmost untrusted** address from the chain, or use a trusted-proxy count.

Express example:

```js
// Trust the first proxy hop only (adjust to your topology).
app.set('trust proxy', 1);

app.get('/whoami', (req, res) => {
  res.json({
    ip: req.ip,                       // computed using trust proxy
    forwardedFor: req.headers['x-forwarded-for'],
    protocol: req.protocol,           // https when X-Forwarded-Proto is trusted
  });
});
```

### 9.4 Why `req.socket.remoteAddress` is not the client

Behind Nginx, Node's TCP peer is the Nginx container/host. This lab's `/api/info` returns both:

- `clientIp` — what Node sees on the socket (Nginx's IP).
- `xRealIp` / `xForwardedFor` — the original client information added by Nginx.

That difference is the whole point of the header demo.

---

## 10. Docker networking for this lab

- Compose creates a user-defined bridge network.
- Service names (`app1`, `app2`, `app3`, `nginx`) resolve via Docker DNS.
- `expose: 3000` makes the port reachable **inside** the network only.
- `ports: "8443:443"` publishes Nginx to the host.
- Backends are never directly reachable from the host — good.
- Named volumes keep cache/logs across container restarts.
- `depends_on` + `healthcheck` ensure Nginx starts after Node is actually ready.

```
host :8080 ──► nginx:80  (redirect)
host :8443 ──► nginx:443 ──► app1/app2/app3:3000
```

---

## 11. Testing with Postman

1. Start the stack:

   ```bash
   docker compose up -d --build
   docker compose ps
   ```

2. Import `postman/Day29-Proxy.postman_collection.json`.
3. Import `postman/Day29-Proxy.postman_environment.json` (or set `baseUrl`).
4. Disable SSL verification for the self-signed cert:
   **Settings → General → SSL certificate verification → OFF**.
5. Run the requests:
   - **Health** → 200, `status: ok`.
   - **Info** → `serverId` is `app-1/2/3`, `xRealIp` and `xForwardedFor` are present.
   - **GET echo** → query echoed.
   - **POST echo** → JSON body echoed.
   - **Cached** → run twice; `X-Cache-Status` goes `MISS` → `HIT`.
   - **Static** → HTML with a long `Cache-Control`.
6. Use the **Collection Runner** on "Load balancing burst" with 9 iterations to see backends rotate.

Useful Postman console checks:

```js
console.log(pm.response.headers.get('X-Backend-Server'));
console.log(pm.response.headers.get('X-Cache-Status'));
console.log(pm.response.json().xForwardedFor);
```

---

## 12. Common errors and what they mean

| Symptom | Likely cause | Fix |
|---|---|---|
| `502 Bad Gateway` | Backend down, wrong host/port, app crashed | Check `docker compose ps`, app logs, upstream names |
| `504 Gateway Timeout` | Backend slower than `proxy_read_timeout` | Raise timeout or fix backend latency |
| `413 Request Entity Too Large` | Body exceeds `client_max_body_size` | Raise limit or stream uploads |
| `499` in logs | Client closed the connection before response | Slow backend or client timeout |
| `400 Request Header Or Cookie Too Large` | Large headers/cookies | Increase buffer sizes carefully |
| `SSL_ERROR_BAD_CERT_DOMAIN` | Cert SAN does not match host | Regenerate cert with correct SAN |
| `NET::ERR_CERT_AUTHORITY_INVALID` | Self-signed cert | Trust cert or disable verification in dev |
| Redirect loop | Wrong `X-Forwarded-Proto` or HTTPS redirect in app | Trust proxy headers correctly |
| `host not found in upstream` | Compose service name typo / app not up | Fix upstream name or startup order |
| Cache always `BYPASS` | Client sends `Cache-Control`, or bypass rule matches | Check `proxy_cache_bypass` |
| Cache never `HIT` | Key includes changing values, or `Set-Cookie` | Inspect key and response headers |

---

## 13. Interview questions

1. Difference between forward and reverse proxy? Give one example of each.
2. Where would you terminate TLS, and why?
3. What is the difference between L4 and L7 load balancing?
4. How does round-robin differ from least-connections? When is `ip_hash` appropriate?
5. How do you preserve client IP through multiple proxies?
6. Why is trusting `X-Forwarded-For` dangerous?
7. How do you prevent cache stampedes?
8. What would you cache and what would you never cache?
9. How do you deploy a new backend version with zero downtime?
10. How do you detect a dead backend in open-source Nginx?
11. Why is `keepalive` in the upstream block important?
12. What happens to in-flight requests during `nginx -s reload`?

---

## 14. Append log

- 2026-11-28 — Initial notes: forward vs reverse proxy, Nginx architecture, load balancing, TLS termination, caching, X-Forwarded headers, Docker networking, Postman, common errors, interview questions.
- TODO: add a WebSocket proxying section (`Upgrade`/`Connection` headers).
- TODO: add rate limiting (`limit_req_zone`) and connection limiting.
- TODO: compare Nginx `ring_hash`/Envoy with this setup.
