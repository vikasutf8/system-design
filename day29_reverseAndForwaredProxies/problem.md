# Problem — Why Put a Reverse Proxy in Front of a Node.js App?

> **Rule for this file: APPEND ONLY.** Never overwrite. Add new findings under a dated heading at the bottom.

---

## 1. Context

We have a working Node.js HTTP API. In the simplest setup the client talks directly to it:

```
Browser / Postman ──────────────► Node.js :3000
```

That works for a demo and fails as soon as the system has real users, real traffic, or real uptime requirements.

The goal of Day 29 is to insert **Nginx as a reverse proxy** and use it to provide:

1. TLS termination.
2. Load balancing across multiple Node.js backends.
3. Static content caching.
4. Response caching for selected API endpoints.
5. Correct client IP propagation with `X-Forwarded-*` headers.
6. A single, observable entry point for logging, timeouts, and security headers.

---

## 2. What breaks when clients talk to Node directly

| # | Problem | Real-world consequence |
|---|---|---|
| P1 | One process = one failure domain | A crash, GC pause, or deploy drops every request |
| P2 | No horizontal scaling | One CPU core serves everything; vertical scaling has a ceiling |
| P3 | TLS inside the app | Certificate reloads, cipher policy, HTTP/2, and OCSP become app concerns |
| P4 | Static files through Node | Event loop and memory wasted on files Nginx can serve with `sendfile` |
| P5 | No caching layer | Every request reaches the app, even for rarely changing data |
| P6 | Client IP is ambiguous | Logs, rate limits, audit trails, and geo rules see the proxy, not the user |
| P7 | No central limits | Slow clients, large bodies, and abusive clients tie up Node workers |
| P8 | No zero-downtime deploy | Restarting the app means downtime or DNS tricks |
| P9 | Security headers are per-app | Every service reimplements HSTS, nosniff, frame options |
| P10 | No traffic shaping | No canary, blue/green, retry, or upstream failover |

### The client IP problem in detail

Once a proxy is in front of the app:

```
Client 203.0.113.7 ──► Nginx 10.0.0.5 ──► Node 10.0.0.6
```

Node sees `10.0.0.5` as the TCP peer. Without headers, every user looks like the proxy:

- Rate limiting becomes global instead of per-user.
- Access logs lose the real client.
- Fraud/audit rules break.
- Geo/IP allowlists break.

The proxy must forward the client address in `X-Forwarded-For` / `X-Real-IP`, and the app must be configured to trust those headers **only from a trusted proxy**.

---

## 3. Forward proxy vs reverse proxy (problem framing)

Both are intermediaries. The difference is **who they stand in front of**.

```
FORWARD PROXY (stands in front of clients / egress)

  Client ──► Forward Proxy ──► Internet / many servers
             (client-side)      (server does not know the proxy)


REVERSE PROXY (stands in front of servers / ingress)

  Internet / many clients ──► Reverse Proxy ──► App servers
                              (server-side)      (client does not know them)
```

| Question | Forward proxy | Reverse proxy |
|---|---|---|
| Who configures it? | Client / OS / browser | Server operator |
| Who knows about it? | Client knows | Client usually does not |
| Hides | The client | The backend servers |
| Typical use | Corporate egress, anonymity, geo bypass, client caching | TLS, LB, caching, WAF, API gateway |
| Example | Squid, corporate proxy, VPN egress | Nginx, Envoy, HAProxy, Cloudflare, ALB |

This lab builds a **reverse proxy**. `learn.md` covers both in depth.

---

## 4. Target architecture

```
                         ┌─────────────────────────────────────────┐
                         │                Docker network            │
                         │                                          │
  Postman / Browser      │   ┌──────────────┐                       │
  ─────── HTTPS :8443 ───┼──►│    Nginx     │                       │
  ─────── HTTP  :8080 ───┼──►│ TLS + LB +   │                       │
                         │   │ cache + logs │                       │
                         │   └──────┬───────┘                       │
                         │          │ round-robin                   │
                         │   ┌──────┼───────────┐                   │
                         │   ▼      ▼           ▼                   │
                         │ app1    app2        app3                 │
                         │ :3000   :3000       :3000                │
                         │   │      │           │                   │
                         │   └──────┴───────────┘                   │
                         │        Node.js HTTP servers              │
                         └─────────────────────────────────────────┘
```

Request path:

1. Client connects to `https://localhost:8443`.
2. Nginx terminates TLS (self-signed cert for the lab).
3. Nginx matches `location` and picks an upstream via round-robin.
4. Nginx adds `Host`, `X-Real-IP`, `X-Forwarded-For`, `X-Forwarded-Proto`, `X-Forwarded-Host`, `X-Forwarded-Port`.
5. Node handles the request and returns JSON including the headers it saw.
6. Nginx logs upstream, cache status, timing, and client IP chain.
7. Static files and `/api/cached` may be served/stored by Nginx without touching Node.

---

## 5. Requirements and acceptance criteria

| # | Requirement | Acceptance test |
|---|---|---|
| R1 | HTTPS works on the edge | `curl -k https://localhost:8443/api/health` → 200 |
| R2 | HTTP redirects to HTTPS | `curl -i http://localhost:8080/api/info` → 301 + `Location: https://...:8443/...` |
| R3 | Load balancing across 3 backends | 9 sequential `/api/info` calls show `app-1`, `app-2`, `app-3` |
| R4 | POST bodies survive the proxy | `POST /api/echo` with JSON returns the same object |
| R5 | Static content is cached by browsers | `Cache-Control: max-age=604800` on `/static/index.html` |
| R6 | API caching works | First `/api/cached` is `MISS`, second is `HIT` within 30s |
| R7 | Client IP is preserved | Backend sees `X-Real-IP` and a valid `X-Forwarded-For` chain |
| R8 | Health checks work | `GET /nginx-health` → `nginx ok`; Docker health is green |
| R9 | Backend failure does not kill the site | Stopping one app still serves traffic through the other two |
| R10 | One entry point for logs/security | Access log includes upstream, cache status, XFF, timings |

---

## 6. Failure scenarios to design for

| Scenario | Expected behavior | Where it is handled |
|---|---|---|
| One Node backend dies | Nginx retries the next upstream / stops using the failed one | `proxy_next_upstream`, `max_fails`, `fail_timeout` |
| All backends die | Nginx returns 502/504 quickly; health endpoint still works | `proxy_connect_timeout`, `proxy_read_timeout` |
| Slow backend | Request times out at 30s, client gets 504, worker is freed | `proxy_read_timeout` |
| Slow client | Nginx buffers the response, backend is not held hostage | `proxy_buffering on` |
| Oversized upload | Rejected with 413 before reaching Node | `client_max_body_size 2m` |
| Cache stampede | One request populates the cache; others wait | `proxy_cache_lock on` |
| Backend error during cache refresh | Stale cached response is served | `proxy_cache_use_stale` |
| Spoofed XFF | Nginx appends the real peer; app must trust only the last hop | `$proxy_add_x_forwarded_for` + app trust policy |
| Certificate expiry | Handshake fails; monitor cert expiry | cert lifecycle / monitoring |
| Deploy of new app version | Add backend, health check, then remove old one | Compose + upstream changes |

---

## 7. What is intentionally out of scope

- Real public CA certificates (the lab uses a self-signed cert).
- WAF / ModSecurity rules.
- HTTP/3 and QUIC.
- OAuth/JWT validation at the edge.
- Multi-region failover.
- Kubernetes Ingress (the same ideas apply, but this lab uses Docker Compose).
- Production-grade cache invalidation (we show TTL + bypass only).

---

## 8. Definition of done

1. `docker compose up -d --build` starts 3 Node backends and Nginx.
2. `docker compose ps` shows all services healthy.
3. `scripts/smoke-test.sh` passes all 7 checks.
4. Postman collection `postman/Day29-Proxy.postman_collection.json` runs GET and POST successfully.
5. `config.md` explains every line of the Compose, Nginx, and Node configuration.
6. `learn.md` explains forward vs reverse proxy, TLS termination, load balancing, caching, and forwarded headers.

---

## 9. Append log

- 2026-11-28 — Initial problem framing: direct-exposure failures, forward vs reverse proxy, target architecture, requirements, acceptance criteria, failure matrix, scope.
- TODO: measure throughput with `ab` / `wrk` with and without Nginx.
- TODO: add a 502/504 lab by stopping all backends.
- TODO: compare Nginx with Envoy/HAProxy for the same setup.
