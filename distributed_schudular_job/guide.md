# Distributed Job Scheduler: Run and Operations Guide

This guide contains the commands to build, run, test, and inspect the scheduler manually. The repository does not start any services automatically.

## 1. What You Are Running

The application is a Spring Boot 4.1.2 / Java 25 distributed job scheduler with:

- PostgreSQL as the source of truth for jobs, executions, cron definitions, and the transactional outbox.
- Redis ZSETs for future scheduling.
- Redis Streams for the ready queue and DLQ.
- A leader lease for promotion and cron scheduling.
- A transactional outbox relay so a committed database job is eventually dispatched.
- Worker leases, retries with exponential backoff, stale-message recovery, and reconciliation.
- Optional `NOOP`, `WEBHOOK`, and `AI_PROMPT` job executors.
- Actuator, Micrometer, Prometheus, and Grafana observability.

Data flow:

```text
POST /api/v1/jobs
  -> PostgreSQL job + outbox (one transaction)
  -> OutboxRelayService
  -> Redis scheduled:{shard} ZSET
  -> PromotionService (leader only)
  -> Redis ready:{shard} Stream
  -> WorkerLoop
  -> PostgreSQL atomic claim
  -> JobExecutor
  -> success / retry / DEAD
  -> Redis ack, retry ZSET, or DLQ stream
```

## 2. Prerequisites

| Tool | Minimum |
|---|---|
| Java | 25 |
| Maven | Not required if using `./mvnw` |
| Docker | Any recent version |
| Docker Compose | v2 recommended |
| curl | For the examples |
| psql / redis-cli | Optional, for inspection |

Check Java:

```bash
java -version
```

The Maven Wrapper is committed, so use `./mvnw` on macOS/Linux and `mvnw.cmd` on Windows.

## 3. Useful Project Files

```text
pom.xml
mvnw
mvnw.cmd
Dockerfile
docker-compose.yml
.env.example
guide.md
swagger.md
issue.md
application.yml                  -> src/main/resources/application.yml
application-local.yml            -> src/main/resources/application-local.yml
V1__init.sql                     -> src/main/resources/db/migration/V1__init.sql
prometheus/prometheus.yml
prometheus/alerts.yml
grafana/provisioning/
grafana/dashboards/scheduler-dashboard.json
```

## 4. Build and Test

From the project root:

```bash
./mvnw clean test
./mvnw clean package
```

The executable JAR is written to:

```text
target/distributed-job-scheduler-0.0.1-SNAPSHOT.jar
```

Skip tests for a faster package:

```bash
./mvnw -DskipTests package
```

Run only the unit tests:

```bash
./mvnw test
```

Current unit tests cover retry backoff, URL/SSRF validation, executor registration, and worker success/retry/dead/stale transitions.

## 5. Run Locally with Infrastructure in Docker

This is the recommended development workflow.

### 5.1 Start PostgreSQL and Redis

Using Compose:

```bash
docker compose up -d postgres redis
docker compose ps
```

Or using plain Docker:

```bash
docker run --name scheduler-postgres \
  -e POSTGRES_DB=scheduler \
  -e POSTGRES_USER=scheduler \
  -e POSTGRES_PASSWORD=scheduler \
  -p 5432:5432 \
  -d postgres:17-alpine

docker run --name scheduler-redis \
  -p 6379:6379 \
  -d redis:7-alpine redis-server --appendonly yes
```

### 5.2 Run the application

Using the packaged JAR:

```bash
SPRING_PROFILES_ACTIVE=local \
java -jar target/distributed-job-scheduler-0.0.1-SNAPSHOT.jar
```

Using Maven:

```bash
SPRING_PROFILES_ACTIVE=local ./mvnw spring-boot:run
```

The `local` profile:

- Enables `http://localhost:8080/mock/webhook`.
- Allows webhook calls to private/loopback addresses for local testing.
- Sets scheduler logging to `DEBUG`.

The base configuration already defaults to:

```text
PostgreSQL: jdbc:postgresql://localhost:5432/scheduler
Redis:      localhost:6379
HTTP:       localhost:8080
```

### 5.3 Verify startup

```bash
curl -sS http://localhost:8080/actuator/health
curl -sS http://localhost:8080/actuator/prometheus | grep '^scheduler_'
```

Expected health status: `UP`.

Flyway creates the schema from `V1__init.sql` on first startup.

## 6. Run the Full Docker Stack

Create local environment values:

```bash
cp .env.example .env
```

Build and start everything:

```bash
docker compose up --build -d
docker compose ps
docker compose logs -f app
```

Services:

| Service | URL |
|---|---|
| Scheduler API | http://localhost:8080 |
| Actuator health | http://localhost:8080/actuator/health |
| Prometheus metrics | http://localhost:8080/actuator/prometheus |
| Prometheus UI | http://localhost:9090 |
| Grafana | http://localhost:3000 |
| RedisInsight | http://localhost:5540 |

Grafana login defaults:

```text
username: admin
password: admin
```

Change `GRAFANA_PASSWORD` in `.env` before exposing Grafana outside your machine.

### 6.1 RedisInsight

Open `http://localhost:5540` and add a Redis database:

| Field | Value |
|---|---|
| Host | `redis` |
| Port | `6379` |
| Database | `0` |
| Username | empty |
| Password | empty unless `REDIS_PASSWORD` is set |

Use `redis` rather than `localhost`: RedisInsight runs in its own container, so `localhost` points back to the RedisInsight container.

Useful views:

- **Browser** — inspect `job:{0}:*` hashes, `scheduled:{0}` ZSET, and `ready:{0}` / `dlq:{0}` streams.
- **Workbench** — run `SCAN 0 MATCH * COUNT 100`, `HGETALL`, `ZRANGE`, `XRANGE`, and `XINFO GROUPS`.

RedisInsight state is stored in the `redisinsight-data` volume. `docker compose down -v` removes it along with the other local data.

Stop the stack:

```bash
docker compose down
```

Stop and delete all data volumes:

```bash
docker compose down -v
```

`down -v` destroys PostgreSQL, Redis, RedisInsight, Prometheus, and Grafana data. Use it only when you want a clean local reset.

## 7. Configuration

Most settings have environment-variable overrides. The main values are:

| Variable | Default | Purpose |
|---|---|---|
| `SERVER_PORT` | `8080` | HTTP port |
| `DB_URL` | local PostgreSQL URL | JDBC URL |
| `DB_USER` | `scheduler` | Database user |
| `DB_PASSWORD` | `scheduler` | Database password |
| `DB_POOL_SIZE` | `20` | Hikari maximum pool size |
| `REDIS_HOST` | `localhost` | Redis host |
| `REDIS_PORT` | `6379` | Redis port |
| `REDIS_TIMEOUT` | `5s` | Redis command timeout; keep above `WORKER_BLOCK_MS` |
| `WORKER_BLOCK_MS` | `2000` | Blocking stream read duration |
| `SCHEDULER_SHARD` | `0` | Redis key shard suffix |
| `WORKER_ENABLED` | `true` | Enable stream consumption |
| `WORKER_CONCURRENCY` | `16` | Worker threads |
| `WORKER_LEASE_MS` | `60000` | Running-job lease |
| `PROMOTION_ENABLED` | `true` | Enable ZSET to stream promotion |
| `LEADER_TTL_MS` | `10000` | Leader lease duration |
| `RETRY_BASE_MS` | `1000` | First retry delay |
| `RETRY_CAP_MS` | `300000` | Maximum retry delay |
| `RECOVERY_INTERVAL_MS` | `5000` | Lease/pending reclaim interval |
| `CRON_ENABLED` | `true` | Enable cron scanning |
| `SCHEDULER_API_KEY` | empty | Optional API key |
| `ALLOW_PRIVATE_NETWORKS` | `false` | Allow webhooks to private IPs |
| `AI_ENABLED` | `false` | Enable the `AI_PROMPT` executor |
| `AI_BASE_URL` | `https://api.openai.com` | OpenAI-compatible base URL |
| `AI_API_KEY` | empty | AI provider key |
| `AI_MODEL` | `gpt-4o-mini` | AI model name |

Configuration is in `src/main/resources/application.yml`. Override values with environment variables rather than editing the file for deployments.

Hibernate uses the Jackson 3 JSON mapper for `jsonb` fields:

```yaml
spring:
  jpa:
    properties:
      hibernate:
        type:
          json_format_mapper: jackson3
```

Do not remove this while the entities use `tools.jackson.databind.JsonNode`.

### 7.1 Important tuning relationship

Set the worker lease longer than the normal job execution time:

```text
WORKER_LEASE_MS > p99 job duration
REDIS_TIMEOUT > WORKER_BLOCK_MS
```

The second rule prevents normal blocking stream reads from being reported as `QueryTimeoutException`.

If the lease expires while a job is still running, another worker can reclaim it. The database generation guard prevents two commits from both succeeding, but the external side effect may still run twice. Webhook jobs send a stable `Idempotency-Key`; downstream systems must honor it.

## 8. API Authentication

Authentication is disabled when `SCHEDULER_API_KEY` is empty.

When configured, every `/api/**` request requires:

```text
X-API-Key: <value>
```

Actuator endpoints are not covered by this filter. Use network policy or a gateway for production actuator protection.

Example:

```bash
curl -sS http://localhost:8080/api/v1/jobs \
  -H 'X-API-Key: change-me'
```

The API key filter is a development convenience. Use OAuth2, mTLS, or an authenticated gateway in production.

### 8.1 Swagger / OpenAPI

After starting the application:

- Swagger UI: `http://localhost:8080/docs`
- Direct Swagger UI: `http://localhost:8080/swagger-ui/index.html`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`

Use **Authorize** in Swagger UI to set `X-API-Key` when `SCHEDULER_API_KEY` is configured. Full documentation, including the OpenAI `AI_PROMPT` example and client generation, is in `swagger.md`.

## 9. API Examples

All examples assume the application is running on `localhost:8080` and no API key is configured.

### 9.1 Submit a NOOP job

```bash
curl -sS -X POST http://localhost:8080/api/v1/jobs \
  -H 'Content-Type: application/json' \
  -H 'X-Client-Id: demo' \
  -H 'Idempotency-Key: noop-1' \
  -d '{
    "type": "NOOP",
    "payload": {"message": "hello"},
    "maxAttempts": 3
  }'
```

The API returns `202 Accepted`. A replay with the same `X-Client-Id` and `Idempotency-Key` returns `200 OK` with the existing job.

### 9.2 Submit a future job

```bash
curl -sS -X POST http://localhost:8080/api/v1/jobs \
  -H 'Content-Type: application/json' \
  -H 'X-Client-Id: demo' \
  -H 'Idempotency-Key: future-1' \
  -d '{
    "type": "NOOP",
    "payload": {"message": "run later"},
    "scheduledAt": "2026-12-01T10:00:00Z",
    "maxAttempts": 3
  }'
```

### 9.3 Get a job

```bash
curl -sS http://localhost:8080/api/v1/jobs/<job-id>
```

Status values:

```text
SCHEDULED, RUNNING, RETRYING, SUCCEEDED, DEAD, CANCELLED
```

### 9.4 Get execution history

```bash
curl -sS http://localhost:8080/api/v1/jobs/<job-id>/executions
```

### 9.5 Cancel a job

```bash
curl -sS -X DELETE http://localhost:8080/api/v1/jobs/<job-id>
```

A running worker may still finish its current external call. The generation guard prevents an old execution from committing success after cancellation.

### 9.6 Reschedule a job

```bash
curl -sS -X PATCH http://localhost:8080/api/v1/jobs/<job-id>/schedule \
  -H 'Content-Type: application/json' \
  -d '{
    "scheduledAt": "2026-12-01T12:00:00Z",
    "resetAttempts": true
  }'
```

### 9.7 Submit a successful webhook job

The `local` profile exposes a mock webhook:

```bash
curl -sS -X POST http://localhost:8080/api/v1/jobs \
  -H 'Content-Type: application/json' \
  -H 'X-Client-Id: demo' \
  -H 'Idempotency-Key: webhook-1' \
  -d '{
    "type": "WEBHOOK",
    "payload": {
      "url": "http://localhost:8080/mock/webhook",
      "method": "POST",
      "headers": {"X-Demo": "true"},
      "body": {"message": "hello from scheduler"}
    },
    "maxAttempts": 3
  }'
```

### 9.8 Demonstrate retries

The mock endpoint fails the first `failTimes` calls:

```bash
curl -sS -X POST http://localhost:8080/api/v1/jobs \
  -H 'Content-Type: application/json' \
  -H 'X-Client-Id: demo' \
  -H 'Idempotency-Key: webhook-retry-1' \
  -d '{
    "type": "WEBHOOK",
    "payload": {
      "url": "http://localhost:8080/mock/webhook",
      "method": "POST",
      "body": {"failTimes": 2}
    },
    "maxAttempts": 3
  }'
```

The first two calls return HTTP 500, then the third succeeds. Backoff uses `RETRY_BASE_MS`, `RETRY_CAP_MS`, and jitter.

### 9.9 Demonstrate the DLQ

This always fails and eventually exhausts retries:

```bash
curl -sS -X POST http://localhost:8080/api/v1/jobs \
  -H 'Content-Type: application/json' \
  -H 'X-Client-Id: demo' \
  -H 'Idempotency-Key: webhook-dlq-1' \
  -d '{
    "type": "WEBHOOK",
    "payload": {
      "url": "http://localhost:8080/mock/webhook",
      "method": "POST",
      "body": {"fail": true}
    },
    "maxAttempts": 2
  }'
```

List the DLQ:

```bash
curl -sS 'http://localhost:8080/api/v1/dlq?limit=20'
```

Replay a DLQ record:

```bash
curl -sS -X POST http://localhost:8080/api/v1/dlq/<record-id>/replay
```

Replay reschedules the job with attempts reset. The stored payload is reused, so a permanently failing payload will fail again.

Mock call count:

```bash
curl -sS http://localhost:8080/mock/webhook/count
```

### 9.10 Optional AI job

Start with AI enabled:

```bash
AI_ENABLED=true \
AI_API_KEY='your-key' \
AI_BASE_URL='https://api.openai.com' \
AI_MODEL='gpt-4o-mini' \
SPRING_PROFILES_ACTIVE=local \
java -jar target/distributed-job-scheduler-0.0.1-SNAPSHOT.jar
```

Submit:

```bash
curl -sS -X POST http://localhost:8080/api/v1/jobs \
  -H 'Content-Type: application/json' \
  -H 'X-Client-Id: demo' \
  -H 'Idempotency-Key: ai-1' \
  -d '{
    "type": "AI_PROMPT",
    "payload": {"prompt": "Explain the scheduler retry policy in one sentence."},
    "maxAttempts": 3
  }'
```

The adapter calls an OpenAI-compatible `/v1/chat/completions` endpoint. It currently validates transport success and records metrics/logs; it does not persist the model response as a job result. Extend the executor if you need response storage.

## 10. Cron Definitions

Cron definitions are stored in PostgreSQL. There is intentionally no cron CRUD endpoint in this project; manage them with SQL or add an internal admin API.

Insert a definition that fires every 30 seconds:

```bash
docker compose exec postgres psql -U scheduler -d scheduler -c "
INSERT INTO cron_definitions
  (id, name, cron_expr, timezone, job_type, payload, max_attempts, enabled, next_fire_at, created_at, updated_at)
VALUES
  (gen_random_uuid(), 'noop-every-30s', '*/30 * * * * *', 'UTC', 'NOOP',
   '{\"message\":\"cron tick\"}'::jsonb, 3, true, now() + interval '30 seconds', now(), now());
"
```

Notes:

- Spring cron expressions use six fields by default: second, minute, hour, day of month, month, day of week.
- The leader scans due definitions every `CRON_INTERVAL_MS`.
- `next_fire_at` is advanced atomically before a job is created, so duplicate leaders do not create duplicate cron jobs.
- If the scheduler was down for a long time, it catches up one occurrence per scan. Disable the definition or reset `next_fire_at` if catch-up is undesirable.

Disable a definition:

```bash
docker compose exec postgres psql -U scheduler -d scheduler -c "
UPDATE cron_definitions SET enabled = false, updated_at = now() WHERE name = 'noop-every-30s';
"
```

## 11. Observability

### 11.1 Health and metrics

```bash
curl -sS http://localhost:8080/actuator/health
curl -sS http://localhost:8080/actuator/metrics
curl -sS http://localhost:8080/actuator/prometheus | grep '^scheduler_'
```

Useful metric names in Prometheus format:

```text
scheduler_leader
scheduler_queue_depth{queue="scheduled"}
scheduler_queue_depth{queue="ready"}
scheduler_queue_depth{queue="dlq"}
scheduler_outbox_pending
scheduler_worker_in_flight
scheduler_jobs_submitted_total
scheduler_jobs_promoted_total
scheduler_jobs_succeeded_total
scheduler_jobs_failed_total
scheduler_jobs_dead_total
scheduler_retries_total
scheduler_jobs_reclaimed_total
scheduler_job_execution_seconds_bucket
scheduler_redis_errors_total
```

### 11.2 Prometheus

Open http://localhost:9090 and query:

```promql
scheduler_queue_depth
scheduler_outbox_pending
sum(scheduler_leader)
sum by (outcome) (rate(scheduler_job_execution_seconds_count[5m]))
```

Alert rules are in `prometheus/alerts.yml`.

### 11.3 Grafana

Open http://localhost:3000. The Prometheus datasource and the `Distributed Job Scheduler` dashboard are provisioned automatically.

Dashboard panels include leader state, DLQ depth, outbox backlog, worker in-flight count, queue depth, execution outcomes, p50/p95 execution latency, promotion/retry/reclaim rates, Redis errors, dead jobs, and outbox failures.

## 12. Direct Redis and PostgreSQL Inspection

### 12.1 Redis

```bash
docker compose exec redis redis-cli ZCARD 'scheduled:{0}'
docker compose exec redis redis-cli ZRANGE 'scheduled:{0}' 0 -1 WITHSCORES
docker compose exec redis redis-cli XLEN 'ready:{0}'
docker compose exec redis redis-cli XINFO GROUPS 'ready:{0}'
docker compose exec redis redis-cli XPENDING 'ready:{0}' workers
docker compose exec redis redis-cli XRANGE 'dlq:{0}' - + COUNT 10
docker compose exec redis redis-cli HGETALL 'job:{0}:<job-id>'
```

### 12.2 PostgreSQL

```bash
docker compose exec postgres psql -U scheduler -d scheduler -c "
SELECT id, type, status, attempts, max_attempts, generation, scheduled_at, last_error
FROM jobs
ORDER BY created_at DESC
LIMIT 10;
"
```

```bash
docker compose exec postgres psql -U scheduler -d scheduler -c "
SELECT id, job_id, generation, attempt, result, error_class, started_at, finished_at
FROM job_executions
ORDER BY started_at DESC
LIMIT 10;
"
```

```bash
docker compose exec postgres psql -U scheduler -d scheduler -c "
SELECT id, job_id, generation, status, attempts, created_at
FROM outbox
ORDER BY id DESC
LIMIT 10;
"
```

## 13. Troubleshooting

Known and resolved startup issues are tracked in `issue.md`.

### Application exits on startup because of Flyway or Hibernate validation

Check the first stack trace in the logs:

```bash
docker compose logs app
```

For a disposable local database, recreate it:

```bash
docker compose down -v
docker compose up --build -d
```

Do not use `down -v` against data you need.

### Jobs remain `SCHEDULED`

Check:

1. The outbox relay is running: `event=outbox.batch.completed`.
2. Redis is reachable: `redis-cli ping`.
3. A leader exists: `sum(scheduler_leader)` or `event=leader.acquired`.
4. The ZSET contains the job: `ZCARD scheduled:{0}`.
5. The ready stream contains the job: `XLEN ready:{0}`.

### Webhook job fails with SSRF/private-address errors

The URL guard rejects loopback and private addresses unless explicitly allowed:

```bash
ALLOW_PRIVATE_NETWORKS=true
```

The `local` profile already sets this. Do not enable it in production unless the URL source is trusted.

### HTTP 401 on `/api/**`

An API key is configured. Add:

```text
X-API-Key: <configured-key>
```

or unset `SCHEDULER_API_KEY` for local development.

### Worker does not consume messages

Check:

```bash
docker compose exec redis redis-cli XINFO GROUPS 'ready:{0}'
```

Also verify:

```text
WORKER_ENABLED=true
REDIS_HOST/REDIS_PORT are correct
```

A `BUSYGROUP` log at startup is normal: it means the consumer group already exists.

### Outbox backlog is growing

Inspect:

```bash
docker compose logs app | grep 'event=outbox'
```

Common causes are Redis unavailability, a job row that no longer exists, or a transaction repeatedly failing. The relay leaves the outbox row `PENDING` when Redis scheduling fails and retries on the next interval.

### A job is stuck in `RUNNING`

The worker lease recovers it after `WORKER_LEASE_MS`. Look for:

```text
event=job.lease.reclaimed
```

If reclaims happen frequently, increase `WORKER_LEASE_MS` or reduce job duration.

### Retry delays are not what you expect

Check `RETRY_BASE_MS`, `RETRY_CAP_MS`, and `RETRY_JITTER_RATIO`. Jitter intentionally randomizes delays within the configured ratio.

### AI jobs fail immediately

- `AI_ENABLED` must be `true`.
- `AI_API_KEY` must be set.
- `AI_BASE_URL` must point to an OpenAI-compatible API.
- A 401/403 is permanent and goes to the DLQ; 429/5xx and timeouts retry.

## 14. Manual Verification Checklist

Run these checks after starting the application:

- [ ] `curl /actuator/health` returns `UP`.
- [ ] `http://localhost:8080/docs` loads Swagger UI and `/v3/api-docs` returns JSON.
- [ ] Submit a `NOOP` job; status becomes `SUCCEEDED`.
- [ ] Submit with the same idempotency key; the same job ID is returned with HTTP 200.
- [ ] Submit a future job; the outbox row becomes `SENT`.
- [ ] Submit a successful `WEBHOOK` job to `/mock/webhook`.
- [ ] Submit a webhook with `failTimes: 2`; execution history shows retries and eventual success.
- [ ] Submit a webhook with `fail: true` and low `maxAttempts`; job becomes `DEAD` and appears in the DLQ.
- [ ] Replay the DLQ record; a new generation is scheduled.
- [ ] Cancel a scheduled job; status becomes `CANCELLED`.
- [ ] Reschedule a cancelled/dead job; status becomes `SCHEDULED`.
- [ ] Insert a cron definition; a new cron job appears within one scan interval.
- [ ] Stop a worker mid-flight or let a lease expire; the job is reclaimed.
- [ ] Stop the leader; another instance acquires the lease.
- [ ] Check Prometheus targets and the Grafana dashboard.

## 15. Production Notes

### 15.1 Production authentication

The built-in `X-API-Key` filter is for development. Choose one of these production patterns:

- **OAuth2/JWT at the gateway or resource server:** require `scheduler:read` for `GET` endpoints and `scheduler:write` for submit/cancel/reschedule/replay. Validate issuer, audience, expiry, and signature; map `sub`/`client_id` to `X-Client-Id` only after validation.
- **mTLS service identity:** terminate at the ingress or service mesh, verify the client certificate chain, and derive the client identity from the certificate subject. Do not trust a client-supplied `X-Client-Id` without an authenticated identity.
- **API gateway:** centralize authentication, rate limiting, request-size limits, and audit logging; keep the application on a private network.

Protect actuator endpoints separately with network policy or gateway auth. Remove `SCHEDULER_API_KEY` only after the external authenticator is enforcing access control.

- The API key filter is not a replacement for OAuth2, mTLS, or an API gateway.
- Keep `ALLOW_PRIVATE_NETWORKS=false` in production.
- Use TLS for PostgreSQL, Redis, and all webhook/AI endpoints.
- Store secrets in a secret manager, not in `.env` or image layers.
- Set `WORKER_LEASE_MS` above the p99 job duration and make external calls idempotent.
- Webhook jobs send `Idempotency-Key: <jobId>:<type>`; downstream services should deduplicate on it.
- Run multiple application instances for worker and leader failover.
- Use one shard per Redis key group initially; add shards only when Redis or worker throughput requires it.
- Monitor DLQ depth, outbox backlog, lease reclaims, leader state, and execution latency.
- Back up PostgreSQL. Redis is a dispatch accelerator; PostgreSQL remains the source of truth.
- The AI adapter is transport-only today. Add response persistence and content-safety controls before using it for business-critical workflows.

## 16. Cleanup

Stop the application with `Ctrl+C`.

Stop local containers:

```bash
docker compose down
```

Remove all local state:

```bash
docker compose down -v
```
