# Low-Level Design (LLD) — Distributed Job Scheduler

**Status:** Draft  
**Last updated:** 2026-11-04  
**Stack:** Java 25, Spring Boot 4.1.2, Maven 3.9+, PostgreSQL 15+, Redis 7+  
**Related documents:** [arch.md](./arch.md) · [plan.md](./plan.md) · [hld.md](./hld.md)

---

## 1. Purpose and Conventions

This document specifies the implementation-level design: schemas, APIs, classes, SQL, Lua scripts, Spring Boot configuration, concurrency rules, and observability instrumentation.

Conventions:

- All timestamps are UTC and stored as `TIMESTAMPTZ`.
- IDs are application-assigned UUIDs. Assigned IDs allow Hibernate/JDBC batching.
- Redis keys are shown for a single logical shard `{0}`. The shard tag is present from day one so the keys can be distributed later without a migration.
- `jobId` is the UUID string form.
- Metrics use Micrometer naming (`scheduler.jobs.submitted`); Prometheus exposes them as `scheduler_jobs_submitted_total`.
- "Terminal state" means `SUCCEEDED`, `DEAD`, or `CANCELLED`.

---

## 2. Project Structure (Industry Standard)

### 2.1 Build and runtime baseline

| Item | Version / choice |
|---|---|
| JDK | Java 25 (`maven.compiler.release=25`) |
| Framework | Spring Boot 4.1.2 (Spring Framework 7.x) |
| Build | Maven 3.9+ with Maven Wrapper (`./mvnw`) |
| Packaging | Spring Boot executable JAR + multi-stage Dockerfile |
| Database | PostgreSQL 15+ (PostgreSQL 17 in Docker Compose) |
| Redis | Redis 7+ (Redis 7.4 in Docker Compose) |
| Migrations | Flyway (`src/main/resources/db/migration`) |
| JSON | Jackson 3 (`tools.jackson`) as provided by Spring Boot 4 |
| API docs | springdoc-openapi 3.1.1 + Swagger UI |
| Observability | Actuator + Micrometer + Prometheus + Grafana |
| Testing | JUnit 5/6, AssertJ, Spring Boot Test, Testcontainers-ready |

Maven standards:

- Parent is `spring-boot-starter-parent` 4.1.2; dependency versions come from the BOM.
- Compiler is configured with `<release>25</release>` and `-parameters`.
- Constructor injection only; no field injection.
- DTOs and configuration properties use Java records.
- `spring-boot-maven-plugin` produces the executable JAR.
- `maven-enforcer-plugin` requires Java 25 and Maven 3.9+.
- `maven-surefire-plugin` runs unit tests; `maven-failsafe-plugin` is reserved for integration tests.
- Maven Wrapper is committed so the build is reproducible without a preinstalled Maven.
- The Docker build uses a multi-stage build and only ships the runtime JAR.

### 2.2 Repository layout

```text
distributed_schudular_job/
├── pom.xml
├── mvnw
├── mvnw.cmd
├── .mvn/wrapper/maven-wrapper.properties
├── Dockerfile
├── docker-compose.yml
├── .env.example
├── guide.md
├── swagger.md
├── prometheus/
│   ├── prometheus.yml
│   └── alerts.yml
├── grafana/
│   ├── dashboards/scheduler-dashboard.json
│   └── provisioning/
│       ├── datasources/datasource.yml
│       └── dashboards/dashboards.yml
├── src/test/java/com/example/scheduler/
├── src/
│   ├── main/
│   │   ├── java/com/example/scheduler/
│   │   ├── resources/
│   │   │   ├── application.yml
│   │   │   ├── db/migration/V1__init.sql
│   │   │   └── lua/
│   │   │       ├── promote.lua
│   │   │       ├── renew.lua
│   │   │       ├── release.lua
│   │   │       ├── reschedule.lua
│   │   │       └── dlq.lua
│   │   └── ...
│   └── test/
│       └── java/com/example/scheduler/
└── ...
```

### 2.3 Java package layout

Packages are organized by feature first, then by layer. This keeps each feature cohesive and prevents a single `service` package from becoming a dumping ground.

```text
com.example.scheduler
├── SchedulerApplication.java
├── common
│   ├── config
│   │   ├── AsyncConfig.java
│   │   ├── OpenApiConfig.java
│   │   ├── RedisConfig.java
│   │   └── SchedulerProperties.java
│   ├── exception
│   │   ├── ApiExceptionHandler.java
│   │   ├── ConflictException.java
│   │   ├── NotFoundException.java
│   │   └── JobExecutionException.java
│   ├── logging
│   │   ├── JobLogContext.java
│   │   └── LoggingAspect.java
│   └── util
│       └── Json.java
├── job
│   ├── controller
│   │   └── JobController.java
│   ├── dto
│   │   ├── JobRequest.java
│   │   ├── JobResponse.java
│   │   ├── RescheduleRequest.java
│   │   └── CancelResponse.java
│   ├── entity
│   │   ├── Job.java
│   │   ├── JobStatus.java
│   │   └── JobExecution.java
│   ├── repository
│   │   ├── JobRepository.java
│   │   ├── JobExecutionRepository.java
│   │   └── JobStateDao.java
│   └── service
│       ├── JobSubmissionService.java
│       ├── JobQueryService.java
│       ├── JobLifecycleService.java
│       └── JobWriteService.java
├── outbox
│   ├── entity
│   │   └── OutboxEntry.java
│   ├── repository
│   │   ├── OutboxRepository.java
│   │   └── OutboxDao.java
│   └── service
│       └── OutboxRelayService.java
├── dispatch
│   ├── config
│   │   └── LuaScriptConfig.java
│   ├── redis
│   │   ├── JobHashStore.java
│   │   ├── RedisKeys.java
│   │   └── RedisStreams.java
│   └── service
│       ├── LeaderElectionService.java
│       ├── PromotionService.java
│       └── DispatchService.java
├── worker
│   ├── executor
│   │   ├── JobExecutor.java
│   │   ├── ExecutorRegistry.java
│   │   ├── NoopJobExecutor.java
│   │   ├── WebhookJobExecutor.java
│   │   └── AiPromptJobExecutor.java
│   ├── service
│   │   ├── WorkerLoop.java
│   │   ├── WorkerService.java
│   │   └── RetryPolicy.java
│   └── support
│       ├── JobExecutionContext.java
│       └── UrlGuard.java
├── recovery
│   ├── service
│   │   ├── PendingReclaimer.java
│   │   ├── Reconciler.java
│   │   ├── DlqService.java
│   │   └── CronService.java
│   └── ...
├── observability
│   ├── health
│   │   ├── ConsumerGroupHealthIndicator.java
│   │   └── SchedulerHealthIndicator.java
│   ├── logging
│   │   └── ObservabilityTaskDecorator.java
│   └── metrics
│       ├── SchedulerMetrics.java
│       └── QueueMetrics.java
├── security
│   ├── ApiKeyFilter.java
│   └── ClientIdentity.java
└── web
    └── MockWebhookController.java
```

### 2.4 Package rules

- `*controller` may depend on `*service` and `*dto`; it must not depend on repositories or entities.
- `*service` owns transactions and business rules; it may depend on repositories, DAOs, and other services.
- `*repository` and `*dao` own persistence only. DAOs are used for atomic SQL such as `UPDATE ... RETURNING` and `FOR UPDATE SKIP LOCKED`.
- `job` is the core feature. Other features may depend on `job`, but `job` must not depend on `worker`, `dispatch`, or `recovery`.
- `worker` may depend on `job`, `dispatch`, and `common`.
- `dispatch` may depend on `job`, `outbox`, and `common`.
- `recovery` may depend on all internal packages except controller code.
- `observability` may be used by every package but must not contain business logic.
- Redis-specific code stays in `dispatch`, `worker`, and `recovery`.
- Entities never leave the service layer. Controllers return DTOs.
- No cyclic dependencies between features.

### 2.5 Logging standard

Every class uses SLF4J. Every controller and service method is logged on entry, success, and failure through `LoggingAspect`, including method name, duration, and outcome. Business flows add explicit step logs for state transitions, external calls, retries, DLQ moves, and recovery actions.

- Use MDC fields: `jobId`, `jobType`, `generation`, `attempt`, `workerId`, `event`, `errorClass`, `traceId`.
- Use Spring Boot structured logging (`logging.structured.format.console=ecs`) for JSON logs.
- Never log payloads, tokens, API keys, personal data, or raw provider responses.
- Do not literally log every source line. Log every meaningful execution step; logging every line is an anti-pattern that increases cost and leaks data. The aspect plus explicit step logs provide complete execution tracing.
- Clear MDC in a `finally` block to avoid leaking context between pooled worker threads.

### 2.6 AI integration

AI is optional and isolated from the scheduler core:

- `AI_PROMPT` is an optional job type handled by `AiPromptJobExecutor`.
- It calls an OpenAI-compatible `/v1/chat/completions` endpoint using configuration, not hard-coded URLs.
- It is disabled by default (`scheduler.ai.enabled=false`).
- The API key is supplied through an environment variable and is never logged.
- AI failures follow the same retry/DLQ rules as any other adapter. Authentication or validation failures are permanent; timeouts and 5xx responses are retryable.
- The scheduler core has no compile-time dependency on an AI vendor SDK, so the provider can be changed without touching dispatch or worker logic.

### 2.7 Local Docker Compose

The repository includes:

- `docker-compose.yml`: PostgreSQL, Redis, RedisInsight, the application, Prometheus, and Grafana.
- `Dockerfile`: multi-stage Maven build with a Java 25 runtime.
- `prometheus/prometheus.yml`: scrapes `/actuator/prometheus`.
- `prometheus/alerts.yml`: leader, DLQ, outbox, failure-rate, and reclaim alerts.
- Grafana provisioning for the Prometheus datasource and the scheduler dashboard.
- `.env.example`: all configurable values with safe local defaults.

See `guide.md` for the exact commands to build, run, verify, and stop the stack.

---

## 3. Domain Model

### 3.1 Job status

```java
public enum JobStatus {
    SCHEDULED,
    RUNNING,
    RETRYING,
    SUCCEEDED,
    DEAD,
    CANCELLED
}
```

`READY` is a dispatch-layer state represented by a message in the ready stream. It is not persisted in PostgreSQL in v1, to avoid an extra database write on the promotion path. If operational reporting requires it, add a best-effort batch update after promotion; workers must still accept `SCHEDULED` and `RETRYING` as claimable states.

### 3.2 PostgreSQL schema (Flyway V1)

```sql
CREATE TABLE jobs (
    id                UUID PRIMARY KEY,
    client_id         VARCHAR(64)  NOT NULL,
    type              VARCHAR(64)  NOT NULL,
    payload           JSONB        NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    scheduled_at      TIMESTAMPTZ  NOT NULL,
    attempts          INT          NOT NULL DEFAULT 0,
    max_attempts      INT          NOT NULL DEFAULT 5,
    generation        BIGINT       NOT NULL DEFAULT 1,
    last_error        TEXT,
    cron_id           UUID,
    fire_time         TIMESTAMPTZ,
    idempotency_key   VARCHAR(128),
    locked_until      TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT jobs_status_check CHECK (
        status IN ('SCHEDULED','RUNNING','RETRYING','SUCCEEDED','DEAD','CANCELLED')
    ),
    CONSTRAINT jobs_attempts_check CHECK (attempts >= 0 AND max_attempts >= 1),
    UNIQUE (cron_id, fire_time)
);

CREATE INDEX idx_jobs_status_scheduled
    ON jobs (status, scheduled_at);

CREATE INDEX idx_jobs_status_locked
    ON jobs (status, locked_until)
    WHERE status = 'RUNNING';

CREATE UNIQUE INDEX ux_jobs_idempotency
    ON jobs (client_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX idx_jobs_type_status
    ON jobs (type, status);
```

```sql
CREATE TABLE outbox (
    id          BIGSERIAL PRIMARY KEY,
    job_id      UUID        NOT NULL,
    generation  BIGINT      NOT NULL,
    status      VARCHAR(8)  NOT NULL DEFAULT 'PENDING',
    attempts    INT         NOT NULL DEFAULT 0,
    last_error  TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT outbox_status_check CHECK (status IN ('PENDING','SENT'))
);

CREATE INDEX idx_outbox_pending
    ON outbox (status, id);
```

```sql
CREATE TABLE job_executions (
    id          BIGSERIAL PRIMARY KEY,
    job_id      UUID        NOT NULL,
    generation  BIGINT      NOT NULL,
    attempt     INT         NOT NULL,
    worker_id   VARCHAR(128),
    started_at  TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    result      VARCHAR(16),
    error_class VARCHAR(128),
    error       TEXT
);

CREATE INDEX idx_job_executions_job
    ON job_executions (job_id, generation);

CREATE INDEX idx_job_executions_started
    ON job_executions (started_at);
```

Optional supporting table for recurring jobs:

```sql
CREATE TABLE cron_definitions (
    id           UUID PRIMARY KEY,
    name         VARCHAR(128) NOT NULL UNIQUE,
    cron_expr    VARCHAR(128) NOT NULL,
    timezone     VARCHAR(64)  NOT NULL DEFAULT 'UTC',
    job_type     VARCHAR(64)  NOT NULL,
    payload      JSONB        NOT NULL,
    max_attempts INT          NOT NULL DEFAULT 5,
    enabled      BOOLEAN      NOT NULL DEFAULT true,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
```

### 3.3 Redis keys

All keys include a shard hash tag. This keeps multi-key Lua scripts on one Redis Cluster slot and allows future sharding.

| Key | Type | Fields / Score | Purpose |
|---|---|---|---|
| `scheduled:{s}` | ZSET | member=`jobId`, score=`scheduled_at` epoch ms | Delayed/due jobs |
| `job:{s}:{jobId}` | HASH | `type`, `payload`, `status`, `scheduled_at`, `attempts`, `max_attempts`, `generation`, `updated_at` | Mutable job metadata |
| `ready:{s}` | STREAM | `job_id`, `generation`, `type`, `enqueued_at` | Ready queue with consumer group `workers` |
| `dlq:{s}` | STREAM | `job_id`, `generation`, `type`, `error_class`, `error`, `failed_at` | Dead jobs |
| `scheduler:leader:{s}` | STRING | `nodeId:epoch` | Leader lease |
| `scheduler:leader:epoch:{s}` | STRING | integer | Optional fencing epoch |

Hash tags are mandatory in key construction:

```java
public final class RedisKeys {
    private final int shard;

    public String scheduled()   { return "scheduled:{" + shard + "}"; }
    public String ready()       { return "ready:{" + shard + "}"; }
    public String dlq()         { return "dlq:{" + shard + "}"; }
    public String job(String id){ return "job:{" + shard + "}:" + id; }
    public String leader()      { return "scheduler:leader:{" + shard + "}"; }
    public String leaderEpoch() { return "scheduler:leader:epoch:{" + shard + "}"; }
}
```

Do not use a bare `job:<id>` key when a shard tag is present, and do not mix keys from different shards inside one Lua script.

### 3.4 Invariants

1. Every job row in a non-terminal state has a corresponding dispatch entry, eventually.
2. A job is executed only when its current `generation` matches the generation observed at claim time.
3. Two workers may race, but only one conditional update can win.
4. `attempts` is incremented when a worker claims the job, not when it fails. A crash therefore consumes an attempt.
5. Redis may lag PostgreSQL. PostgreSQL wins on conflict.
6. Terminal states are immutable except through explicit operator replay, which creates a new generation.
7. `READY` is not persisted; the database uses `SCHEDULED` or `RETRYING` until a worker claims the job.

---

## 4. API Specification

Base path: `/api/v1`. Content type: `application/json`. Errors use RFC 7807 Problem Details.

Interactive documentation is available at `/docs` (and `/swagger-ui/index.html`); the generated schema is at `/v3/api-docs`. See `swagger.md` for URLs, authentication, and OpenAI examples.

### 4.1 Submit a job

`POST /api/v1/jobs`

Headers:

| Header | Required | Notes |
|---|---|---|
| `Authorization` | Yes | Bearer token or mTLS identity |
| `Idempotency-Key` | Recommended | Max 128 chars; scoped to authenticated `client_id` |
| `Content-Type` | Yes | `application/json` |

Request:

```json
{
  "type": "WEBHOOK",
  "payload": {
    "url": "https://partner.example.com/hook",
    "method": "POST",
    "body": { "applicationId": "APP-10001" }
  },
  "scheduledAt": "2026-11-04T10:15:00Z",
  "maxAttempts": 5
}
```

Validation:

- `type` is required, max 64 chars, and must map to a registered executor.
- `payload` is required and must be a JSON object; size limit 64 KB by default.
- `scheduledAt` is optional; if absent, use `now`. Past times are accepted and become immediately due.
- `maxAttempts` is optional; default 5, allowed range 1–20.
- Webhook URLs must pass the SSRF allow-list at submission time and again before execution.

Response `202 Accepted`:

```json
{
  "jobId": "0b3f5e6a-7f4e-4f85-9d6c-1a2b3c4d5e6f",
  "status": "SCHEDULED",
  "scheduledAt": "2026-11-04T10:15:00Z",
  "createdAt": "2026-11-04T10:00:00Z"
}
```

If the same `Idempotency-Key` was already used by this client, return `200 OK` with the original job and header `Idempotent-Replay: true`.

### 4.2 Get a job

`GET /api/v1/jobs/{jobId}`

Response `200 OK`:

```json
{
  "jobId": "0b3f5e6a-7f4e-4f85-9d6c-1a2b3c4d5e6f",
  "type": "WEBHOOK",
  "status": "RETRYING",
  "attempts": 2,
  "maxAttempts": 5,
  "generation": 3,
  "scheduledAt": "2026-11-04T10:15:30Z",
  "lastError": "HTTP 503 from partner",
  "createdAt": "2026-11-04T10:00:00Z",
  "updatedAt": "2026-11-04T10:15:30Z"
}
```

The response must not include the full payload by default. Add `?includePayload=true` only for authorized operators.

### 4.3 Cancel a job

`POST /api/v1/jobs/{jobId}/cancel`

Allowed from `SCHEDULED`, `RETRYING`, or `RUNNING`.

```sql
UPDATE jobs
SET status = 'CANCELLED',
    generation = generation + 1,
    locked_until = NULL,
    updated_at = now()
WHERE id = :id
  AND status IN ('SCHEDULED','RETRYING','RUNNING');
```

The service then removes the job from the scheduled ZSET. An in-flight worker's result is rejected by the generation guard. If the job is already terminal, return `409 Conflict`.

### 4.4 Reschedule a job

`POST /api/v1/jobs/{jobId}/reschedule`

Request:

```json
{ "scheduledAt": "2026-11-04T12:00:00Z" }
```

Allowed from `SCHEDULED`, `RETRYING`, or `DEAD`. For `DEAD`, rescheduling also resets `attempts` to 0 if the request explicitly sets `resetAttempts=true`. The update increments `generation`, sets `status=SCHEDULED`, and adds the job to the ZSET.

### 4.5 DLQ operations

`GET /api/v1/dlq?limit=50` and `POST /api/v1/dlq/{jobId}/replay` are operator-only endpoints. Replay:

- Requires an operator role.
- Creates a new generation and resets attempts.
- Writes an audit log entry.
- Is rate limited and idempotent per `jobId` + generation.

### 4.6 Error model

```json
{
  "type": "https://errors.example.com/invalid-request",
  "title": "Invalid request",
  "status": 400,
  "detail": "maxAttempts must be between 1 and 20",
  "instance": "/api/v1/jobs",
  "traceId": "3f9a..."
}
```

| Status | When |
|---|---|
| 400 | Validation failure |
| 401 | Missing or invalid credentials |
| 403 | Insufficient scope / SSRF rejection |
| 404 | Unknown job |
| 409 | Invalid state transition or concurrent modification |
| 413 | Payload too large |
| 429 | Backpressure or rate limit |
| 503 | Dependency unavailable; safe to retry with the same idempotency key |

### 4.7 Operational endpoints

| Endpoint | Purpose |
|---|---|
| `/actuator/health/liveness` | JVM/process liveness |
| `/actuator/health/readiness` | PostgreSQL, Redis, consumer group readiness |
| `/actuator/prometheus` | Prometheus scrape |
| `/actuator/metrics` | Debugging only; not for production dashboards |

Restrict Actuator endpoints to the management network and authenticated scrapers.

---

## 5. State Machine

```
                    submit
                      |
                      v
                 +-----------+
                 | SCHEDULED |
                 +-----+-----+
             cancel |    | promote + claim
                    v    v
              +-----------+     success     +-----------+
              |  RUNNING  | ---------------> | SUCCEEDED |
              +-----+-----+                  +-----------+
                    |
            failure |
        +-----------+-----------+
        |                       |
 attempts < max          attempts >= max
        |                       |
        v                       v
  +-----------+           +-----------+
  | RETRYING  |           |   DEAD    |
  +-----+-----+           +-----------+
        |                       |
        | due + claim           | replay
        v                       v
     RUNNING                 SCHEDULED
```

Transition table:

| From | To | Trigger | Guard |
|---|---|---|---|
| — | `SCHEDULED` | Submit / cron / replay | Valid request, unique idempotency key |
| `SCHEDULED` | `RUNNING` | Worker claim | `generation` matches, attempts < max |
| `SCHEDULED` | `CANCELLED` | Cancel | Current status is `SCHEDULED` |
| `RETRYING` | `RUNNING` | Worker claim | `generation` matches, attempts < max |
| `RETRYING` | `CANCELLED` | Cancel | Current status is `RETRYING` |
| `RUNNING` | `SUCCEEDED` | Execution success | `generation` matches |
| `RUNNING` | `RETRYING` | Retryable failure | `generation` matches, attempts < max |
| `RUNNING` | `DEAD` | Permanent failure or attempts exhausted | `generation` matches |
| `RUNNING` | `CANCELLED` | Cancel | Current status is `RUNNING`; generation bump invalidates worker |
| `DEAD` | `SCHEDULED` | Operator replay/reschedule | Authorized operator, explicit reset |

Every transition that can race with a worker includes `generation = :expectedGeneration` in the `WHERE` clause. Zero updated rows means the caller lost ownership; the caller must not retry the same state write.

---

## 6. Component Designs

### 6.1 JobSubmissionService

Responsibilities:

- Validate the request and resolve the authenticated `client_id`.
- Generate a UUID.
- Insert `jobs` and `outbox` in one transaction.
- Handle idempotency conflicts by returning the existing job.
- Emit `scheduler.jobs.submitted` and submit latency metrics.

```java
@Service
public class JobSubmissionService {
    private final JobRepository jobs;
    private final OutboxRepository outbox;
    private final Clock clock;

    @Transactional
    public Job submit(String clientId, IdempotencyKey key, JobRequest request) {
        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        Job job = Job.scheduled(id, clientId, request, now);
        jobs.save(job);
        outbox.save(OutboxEntry.pending(id, job.getGeneration(), now));
        return job;
    }
}
```

Idempotency conflict path:

1. Catch `DataIntegrityViolationException` on the partial unique index.
2. Handle the conflict in a **new transaction** (`REQUIRES_NEW` or a separate service call). The failed transaction is rollback-only and must not be reused for the lookup.
3. Query the existing job by `(client_id, idempotency_key)`.
4. If the request fingerprint differs, return `409 Conflict`.
5. Otherwise return the existing job with `Idempotent-Replay: true`.

Store a canonical request fingerprint (SHA-256 of type + payload + scheduledAt + maxAttempts) in the job or a separate column if strict idempotency is required. A simpler v1 may return the existing job without fingerprint comparison; document that choice.

### 6.2 OutboxRelay

Runs on every scheduler-core replica. Database row locks provide coordination; no leader is required.

```sql
SELECT id, job_id, generation
FROM outbox
WHERE status = 'PENDING'
ORDER BY id
LIMIT :batchSize
FOR UPDATE SKIP LOCKED;
```

For each row:

1. Read the job from PostgreSQL.
2. `HSET job:{s}:{id}` with type, payload, status, scheduled_at, attempts, max_attempts, generation.
3. `ZADD scheduled:{s} NX <scheduled_at_ms> <id>`.
4. Set outbox `status='SENT'`, `updated_at=now()`.
5. Commit.

Failure handling:

- Redis failure: roll back, leave rows `PENDING`, increment failure metric, retry after a delay.
- Redis success but DB commit failure: rows remain pending; the next relay repeats idempotent `HSET`/`ZADD` operations.
- Poison outbox row: increment `attempts`; after a threshold, mark `last_error` and alert. Do not silently drop.

### 6.3 LeaderElector

Algorithm:

1. Generate a unique node token: `nodeId:epoch`, where `epoch` is obtained from `INCR scheduler:leader:epoch:{s}`.
2. Attempt `SET scheduler:leader:{s} <token> NX PX <leaseTtlMs>`.
3. If acquired, start a renewal task every `renewIntervalMs` (TTL / 3).
4. Renewal Lua:

```lua
-- KEYS[1] = leader key
-- ARGV[1] = expected token
-- ARGV[2] = ttl ms
if redis.call('GET', KEYS[1]) == ARGV[1] then
    return redis.call('PEXPIRE', KEYS[1], ARGV[2])
end
return 0
```

5. If renewal returns 0, immediately stop promotion and log a leadership-loss event.
6. On shutdown, release the lease only if the token still matches.

Defaults: TTL 10 s, renew every 3 s. The failover window is therefore up to 10 s.

### 6.4 PromotionService

Runs only while the instance holds a valid lease.

Inputs:

- `nowMs`
- `batchSize` (default 1000)
- Leader token
- Shard tag

Lua script:

```lua
-- KEYS[1] = scheduled:{s}
-- KEYS[2] = ready:{s}
-- KEYS[3] = scheduler:leader:{s}
-- ARGV[1] = nowMs
-- ARGV[2] = batchSize
-- ARGV[3] = leader token
-- ARGV[4] = shard tag
-- returns { promotedCount, maxLagMs, -1 if not leader }

if redis.call('GET', KEYS[3]) ~= ARGV[3] then
    return { -1, 0 }
end

local items = redis.call(
    'ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1],
    'LIMIT', 0, ARGV[2], 'WITHSCORES'
)

local promoted = 0
local maxLag = 0
local jobPrefix = 'job:{' .. ARGV[4] .. '}:'

for i = 1, #items, 2 do
    local id = items[i]
    local score = tonumber(items[i + 1])
    local lag = tonumber(ARGV[1]) - score
    if lag > maxLag then maxLag = lag end

    local generation = redis.call('HGET', jobPrefix .. id, 'generation') or '1'
    local jobType = redis.call('HGET', jobPrefix .. id, 'type') or 'UNKNOWN'

    redis.call('XADD', KEYS[2], '*',
        'job_id', id,
        'generation', generation,
        'type', jobType,
        'enqueued_at', ARGV[1])

    redis.call('ZREM', KEYS[1], id)
    promoted = promoted + 1
end

return { promoted, maxLag }
```

Notes:

- The leader-token check prevents a paused former leader from promoting after losing its lease.
- `XADD` + `ZREM` are atomic within the script. If the process crashes after the script, the job is already in the stream; no loss.
- In Redis Cluster, all keys must share the `{s}` hash tag. The dynamic `job:{s}:{id}` key is slot-safe because it uses the same tag.
- The script is intentionally simple. Do not add network calls, large loops, or unbounded work.

Promotion loop:

```java
@Scheduled(fixedDelayString = "${scheduler.promotion.interval-ms:1000}")
public void promote() {
    if (!leaderElector.hasValidLease()) return;
    PromotionResult result = promotionService.promoteDueBatch();
    metrics.recordPromotion(result);
}
```

Use a dedicated single-thread scheduler for promotion so promotion, relay, and recovery do not contend with each other. `fixedDelay` is intentional: the next run starts after the previous one finishes, so a slow Redis call cannot create overlapping promotion runs.

### 6.5 WorkerLoop

Worker startup:

1. Generate `consumerName = hostname + "-" + pid + "-" + shortUuid`.
2. Ensure the consumer group exists: `XGROUP CREATE ready:{s} workers 0 MKSTREAM`; ignore `BUSYGROUP`. Starting at `0` ensures messages promoted before the first worker started are delivered. If the stream is guaranteed empty during bootstrap, `$` is also safe; do not use `$` after promotion has begun.
3. Start a single reader thread.
4. On shutdown, stop reading and wait for in-flight tasks.

Read loop pseudocode:

```java
while (running) {
    List<StreamMessage> messages = redis.xreadGroup(
        "workers", consumerName, count, blockMs, "ready:{s}", ">"
    );

    for (StreamMessage message : messages) {
        workerExecutor.execute(() -> process(message));
    }
}
```

`workerExecutor` must be bounded. If all slots and the queue are full, the reader blocks or stops reading (backpressure) rather than creating unbounded work.

Processing algorithm:

```text
process(message):
  jobId = message.job_id
  gen   = message.generation

  job = jobs.findById(jobId)
  if job is terminal or job.generation != gen:
      XACK ready workers message.id
      metrics.staleUpdate("claim")
      return

  // Claim atomically.
  claimed = jobs.claim(jobId, gen)   // UPDATE ... RETURNING attempts, max_attempts
  if not claimed:
      XACK ready workers message.id
      metrics.staleUpdate("claim")
      return

  redis.updateJobHash(claimed, "RUNNING")   // best effort; PostgreSQL remains authoritative
  startedAt = now()
  timer.start()
  try:
      executorRegistry.get(job.type).execute(job, idempotencyKey(job))
      // Success is conditional on generation.
      updated = jobs.markSucceeded(jobId, gen)
      if updated: redis.updateJobHash(claimed, "SUCCEEDED")   // best effort
      XACK ready workers message.id
      if not updated: metrics.staleUpdate("success")
  catch retryable error:
      failures = claimed.attempts
      if failures >= claimed.maxAttempts:
          jobs.markDead(jobId, gen, error)
          redis.updateJobHash(claimed, "DEAD")   // best effort
          redis.dlqAndAck(jobId, gen, error, message.id)
      else:
          next = retryPolicy.nextAt(failures, now())
          jobs.markRetrying(jobId, gen, next, error)
          redis.rescheduleAndAck(jobId, next, gen + 1, message.id)
  catch permanent error:
      jobs.markDead(jobId, gen, error)
      redis.updateJobHash(claimed, "DEAD")   // best effort
      redis.dlqAndAck(jobId, gen, error, message.id)
  finally:
      metrics.recordExecution(job.type, outcome, timer.duration())
```

Important ordering:

- Update PostgreSQL first, then Redis, then `XACK`. If the process crashes between the database update and the ack, the message remains pending and will be reclaimed. The reclaimer inspects PostgreSQL and repairs/acknowledges accordingly.
- If the database update matches zero rows, the worker lost ownership. It must still ack the obsolete message and must not write any further state.
- Never call the external API while holding a database transaction.

### 6.6 Claim SQL

```sql
UPDATE jobs
SET status = 'RUNNING',
    attempts = attempts + 1,
    locked_until = :leaseUntil,
    updated_at = now()
WHERE id = :id
  AND generation = :generation
  AND status IN ('SCHEDULED', 'RETRYING')
  AND attempts < max_attempts
RETURNING attempts, max_attempts, generation, type, payload;
```

If zero rows are returned, the job is either terminal, already claimed, or has a newer generation. The worker acks and skips.

### 6.7 Success, retry, and dead transitions

Success:

```sql
UPDATE jobs
SET status = 'SUCCEEDED',
    last_error = NULL,
    locked_until = NULL,
    updated_at = now()
WHERE id = :id
  AND generation = :generation
  AND status = 'RUNNING';
```

Retry:

```sql
UPDATE jobs
SET status = 'RETRYING',
    generation = generation + 1,
    scheduled_at = :nextRetryAt,
    last_error = :error,
    locked_until = NULL,
    updated_at = now()
WHERE id = :id
  AND generation = :generation
  AND status = 'RUNNING'
RETURNING generation;
```

Dead:

```sql
UPDATE jobs
SET status = 'DEAD',
    last_error = :error,
    locked_until = NULL,
    updated_at = now()
WHERE id = :id
  AND generation = :generation
  AND status = 'RUNNING';
```

Retry Redis update (Lua, after the DB commit):

```lua
-- KEYS[1] = scheduled:{s}
-- KEYS[2] = ready:{s}
-- ARGV[1] = jobId
-- ARGV[2] = nextScoreMs
-- ARGV[3] = attempts
-- ARGV[4] = generation
-- ARGV[5] = messageId
-- ARGV[6] = shard tag
local jobKey = 'job:{' .. ARGV[6] .. '}:' .. ARGV[1]
redis.call('HSET', jobKey,
    'status', 'RETRYING',
    'attempts', ARGV[3],
    'generation', ARGV[4],
    'scheduled_at', ARGV[2])
redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
redis.call('XACK', KEYS[2], 'workers', ARGV[5])
return 1
```

Dead-letter Redis update:

```lua
-- KEYS[1] = ready:{s}
-- KEYS[2] = dlq:{s}
-- ARGV[1] = jobId, ARGV[2] = generation, ARGV[3] = type
-- ARGV[4] = errorClass, ARGV[5] = error, ARGV[6] = failedAtMs
-- ARGV[7] = messageId
redis.call('XADD', KEYS[2], '*',
    'job_id', ARGV[1],
    'generation', ARGV[2],
    'type', ARGV[3],
    'error_class', ARGV[4],
    'error', ARGV[5],
    'failed_at', ARGV[6])
redis.call('XACK', KEYS[1], 'workers', ARGV[7])
return 1
```

Ack-only for stale/obsolete messages:

```lua
redis.call('XACK', KEYS[1], 'workers', ARGV[1])
return 1
```

### 6.8 RetryPolicy

```java
public final class RetryPolicy {
    private final long baseMs;
    private final long capMs;
    private final double jitterRatio;

    public Instant nextAt(int attempt, Instant now) {
        long exponential = Math.min(capMs, baseMs * (1L << Math.min(attempt - 1, 20)));
        long jitter = (long) (exponential * jitterRatio);
        long delay = exponential - jitter
                   + ThreadLocalRandom.current().nextLong(jitter + 1);
        return now.plusMillis(Math.max(0, delay));
    }
}
```

Defaults:

| Parameter | Value |
|---|---|
| `baseMs` | 1000 |
| `capMs` | 300000 (5 min) |
| `jitterRatio` | 0.5 |
| `maxAttempts` | 5 |

Error classification:

| Class | Examples | Action |
|---|---|---|
| Retryable | Connect timeout, read timeout, HTTP 429, HTTP 5xx, transient DNS | Retry with backoff |
| Permanent | HTTP 400, 401, 403, 404, 422, schema validation failure, SSRF rejection | `DEAD` immediately |
| Unknown | Unexpected runtime exception | Treat as retryable once; log with stack trace |

Per-provider circuit breakers and rate limits are recommended around adapters. When the circuit is open, fail fast as retryable so the job is rescheduled rather than occupying a worker.

### 6.9 PendingReclaimer

Runs periodically (for example every 30 s) on each scheduler-core replica.

```text
XAUTOCLAIM ready:{s} workers <consumer> <minIdleMs> 0-0 COUNT <n>
```

For each reclaimed message:

1. Load the job from PostgreSQL.
2. If `SUCCEEDED` or `CANCELLED`: `XACK`; it is obsolete.
3. If `DEAD`: ensure a DLQ entry exists (re-add it if needed), then `XACK`. Duplicate DLQ entries are possible and must be deduplicated by `jobId` + `generation` during inspection.
4. If `RETRYING`: ensure `ZADD scheduled:{s} NX scheduled_at id`; `XACK`.
5. If `SCHEDULED`: ensure it is present in the ZSET; `XACK` (it will be promoted again).
6. If `RUNNING` and `locked_until <= now()`: the claim expired. Transition the job to `RETRYING` with a new generation (or `DEAD` if attempts are exhausted), add it to the ZSET, and `XACK` the old message. Do not execute the job in the reclaimer.
7. If `RUNNING` and `locked_until > now()`: another worker still owns a valid lease. This should not happen when `minIdleMs > leaseTtl`; log a warning, re-add the message to the ready stream, and `XACK` the old one. The duplicate is safe because the worker result is generation-guarded.

The reclaimer repairs state; it does not invoke external APIs. This keeps recovery fast and avoids duplicating side effects from a recovery path.

### 6.10 Reconciler

Runs every 60 s with a batch limit.

Algorithm:

1. Find jobs in `SCHEDULED` or `RETRYING` whose `scheduled_at <= now + lookahead`.
2. For each, check whether the Redis hash exists and whether the ZSET score matches.
3. Missing or mismatched entries: `HSET` the authoritative values and `ZADD` the correct score.
4. Find `RUNNING` jobs with `locked_until <= now`; hand them to the same recovery logic as the pending reclaimer.
5. Compare Redis hash `generation`, `attempts`, and `status` with PostgreSQL; repair Redis from PostgreSQL.
6. Never overwrite PostgreSQL from Redis.
7. Emit `scheduler.reconcile.repairs` and `scheduler.reconcile.scanned`.

The reconciler must be idempotent and rate limited. Multiple replicas may run it concurrently because all operations are idempotent, but use a database advisory lock or a Redis lease if the scan cost becomes significant.

### 6.11 CronService

1. On startup, load enabled rows from `cron_definitions`.
2. Register each schedule with Spring's `TaskScheduler` or `CronTrigger`.
3. On fire, compute the deterministic `fire_time` from the cron expression and timezone.
4. In one transaction, insert the job with `cron_id` and `fire_time` plus its outbox row.
5. A duplicate-key violation on `UNIQUE(cron_id, fire_time)` means another instance already created this instance; increment `scheduler.cron.duplicates` and return.
6. Missing an instance is prevented by the unique constraint only if at least one instance attempts it; run cron registration on all scheduler-core replicas for redundancy.

Cron jobs are ordinary jobs once created. They receive the same retry, DLQ, and recovery behavior.

### 6.12 DLQ replay

Replay is an operator action:

1. Validate operator authorization.
2. Load the job; require `status='DEAD'`.
3. Transition to `SCHEDULED` with `generation = generation + 1`, `attempts = 0`, `scheduled_at = now`, `last_error = NULL`.
4. Insert a new outbox row.
5. Write an audit record with operator identity, reason, and timestamp.
6. Emit `scheduler.dlq.replayed_total`.

Replay must be idempotent per `jobId` + current generation. Repeated clicks should not create multiple new generations; use an optimistic update with the observed generation.

### 6.13 Executor adapters

```java
public interface JobExecutor {
    String type();
    void execute(Job job, String idempotencyKey) throws JobExecutionException;
}
```

Rules:

- Each adapter validates its own payload schema before use.
- Every external call has connect and read timeouts.
- Every mutating call sends an idempotency key when the provider supports one.
- Redirects are disabled or revalidated against the SSRF allow-list.
- Adapters do not write to the database or Redis; they only perform the external operation.
- Adapters throw a typed exception carrying an error class and retryability.

Webhook idempotency key:

```text
sha256(jobId + ":" + generation + ":" + type)
```

Using the generation means a replay after a terminal failure gets a new key only if that is the desired business behavior. If the provider requires one key per logical operation across retries, use `jobId + ":" + type` instead. Decide per adapter and document it.

---

## 7. Concurrency and Correctness Analysis

| Race | Protection |
|---|---|
| Two leaders promote simultaneously | Leader token check inside the promote Lua; promotion is idempotent even during overlap |
| Duplicate due promotion | `ZREM` in the same Lua script as `XADD` |
| Two workers claim one message | Consumer group delivers to one consumer; a reclaim can create a second delivery, but the generation claim update allows only one winner |
| Zombie worker writes result | Conditional update includes `generation` and `status='RUNNING'` |
| Cancel races with execution | Cancel increments `generation`; worker's update matches zero rows |
| Redis write succeeds, DB fails | Outbox retry and idempotent `HSET`/`ZADD`; reconciler repairs |
| DB write succeeds, Redis fails | Message stays in PEL; reclaimer/reconciler repairs from DB |
| Crash after success DB write, before ack | Reclaimer sees terminal state and acks |
| Crash after failure DB write, before retry ZADD | Reclaimer sees `RETRYING` and schedules it |
| Duplicate cron instance | Database unique constraint |
| Outbox relay duplicate | `HSET` and `ZADD NX` are idempotent; `SENT` update is idempotent |
| External API succeeded but client crashed | Provider idempotency key or duplicate detection; at-least-once remains |

Lock ordering and transaction rules:

- Never hold a database transaction open across a Redis call or an external API call.
- Use short transactions for job state updates.
- Redis scripts are atomic but must remain short; do not scan unbounded key ranges.
- Worker threads do not share mutable job state; each message has its own execution context.

---

## 8. Timeout and Lease Rules

| Timeout | Default | Rule |
|---|---|---|
| External connect timeout | 2 s | Must be shorter than the read timeout |
| External read timeout | 10 s | Per adapter |
| Per-job execution timeout | 30 s | Enforced by the worker and adapter |
| Worker lease (`locked_until`) | 60 s | Greater than the job timeout plus margin |
| Stream visibility threshold | 60 s | Equal to or greater than the lease |
| Leader lease | 10 s | Renew every 3 s |
| Graceful shutdown drain | 30 s | Less than Kubernetes termination grace period |
| Prometheus scrape interval | 15 s | Align with alert evaluation |

If a job can exceed 30 s:

1. Set a per-type timeout.
2. Set `locked_until` to `now + timeout + margin`.
3. Start a heartbeat that extends `locked_until` every `timeout / 3`.
4. Do not exceed the downstream API's own timeout budget.

---

## 9. Spring Boot Configuration and Optimizations

### 9.1 Application entry point

```java
@SpringBootApplication
public class SchedulerApplication {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(SchedulerApplication.class);
        // Default is false. A role-specific profile may enable it on API pods only.
        app.setLazyInitialization(false);
        app.run(args);
    }
}
```

Do not enable lazy initialization on scheduler or worker roles. `@Scheduled` beans and worker bootstrap beans must be created eagerly; otherwise schedules may never be registered. If API startup time is critical, enable it only for the `api` profile and annotate all scheduled/infrastructure beans with `@Lazy(false)`.

### 9.2 Auto-configuration exclusions

Prefer property-based exclusions so the application does not compile against unused classes:

```yaml
spring:
  autoconfigure:
    exclude:
      - org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration
      - org.springframework.boot.autoconfigure.quartz.QuartzAutoConfiguration
      - org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration
```

Rules:

- Keep `DataSourceAutoConfiguration`: this project uses JPA/JDBC.
- Keep `SecurityAutoConfiguration`: the API is authenticated.
- Exclude only auto-configurations whose dependencies are present but unused.
- Verify every profile starts with a context test.

### 9.3 Component scanning

```java
@ComponentScan(
    basePackages = "com.company.scheduler",
    excludeFilters = @ComponentScan.Filter(
        type = FilterType.REGEX,
        pattern = "com\\.company\\.scheduler\\.legacy\\..*"
    )
)
```

Prefer deleting legacy packages or moving them to a separate module. Regex filters are fragile and can hide required beans. A context-startup test must assert that the expected schedulers, consumers, and health indicators are present.

### 9.4 Base configuration

```yaml
spring:
  application:
    name: distributed-job-scheduler
  profiles:
    default: local
  datasource:
    url: ${DB_URL:jdbc:postgresql://localhost:5432/scheduler}
    username: ${DB_USERNAME:scheduler}
    password: ${DB_PASSWORD:scheduler}
    hikari:
      maximum-pool-size: ${DB_POOL_SIZE:20}
      minimum-idle: 5
      connection-timeout: 3000
      idle-timeout: 600000
      max-lifetime: 1800000
  jpa:
    open-in-view: false
    hibernate:
      ddl-auto: validate
    properties:
      hibernate:
        jdbc:
          batch_size: 50
        order_inserts: true
        order_updates: true
        generate_statistics: false
        type:
          json_format_mapper: jackson3
  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: ${REDIS_PORT:6379}
      timeout: 5s
      lettuce:
        pool:
          max-active: 16
          max-idle: 8
          min-idle: 2
  jackson:
    default-property-inclusion: non_null
    serialization:
      fail-on-empty-beans: false
  lifecycle:
    timeout-per-shutdown-phase: 30s
  task:
    scheduling:
      pool:
        size: 4

server:
  shutdown: graceful
  tomcat:
    threads:
      max: 100

management:
  endpoints:
    web:
      exposure:
        include: health,info,prometheus
  endpoint:
    health:
      probes:
        enabled: true
      show-details: when_authorized
  metrics:
    tags:
      application: ${spring.application.name}
    distribution:
      percentiles-histogram:
        http.server.requests: true
        scheduler.job.execution: true
        scheduler.job.end_to_end: true
      slo:
        http.server.requests: 50ms,100ms,250ms,1s
```

### 9.5 Scheduler tuning properties

```yaml
scheduler:
  shard: ${SCHEDULER_SHARD:0}
  promotion:
    enabled: true
    interval-ms: 1000
    batch-size: 1000
  leader:
    ttl-ms: 10000
    renew-ms: 3000
  outbox:
    relay-interval-ms: 500
    batch-size: 100
  worker:
    concurrency: ${WORKER_CONCURRENCY:16}
    batch-size: 32
    block-ms: 2000
    lease-ms: 60000
    min-idle-ms: 60000
  retry:
    base-ms: 1000
    cap-ms: 300000
    jitter-ratio: 0.5
  reconcile:
    interval-ms: 60000
    batch-size: 500
  dlq:
    replay-rate-limit-per-minute: 10
```

Type-safe binding:

```java
@ConfigurationProperties(prefix = "scheduler")
public record SchedulerProperties(
    int shard,
    Promotion promotion,
    Leader leader,
    Outbox outbox,
    Worker worker,
    Retry retry,
    Reconcile reconcile
) {
    public record Promotion(boolean enabled, long intervalMs, int batchSize) {}
    public record Leader(long ttlMs, long renewMs) {}
    public record Outbox(long relayIntervalMs, int batchSize) {}
    public record Worker(int concurrency, int batchSize, long blockMs,
                         long leaseMs, long minIdleMs) {}
    public record Retry(long baseMs, long capMs, double jitterRatio) {}
    public record Reconcile(long intervalMs, int batchSize) {}
}
```

### 9.6 Async configuration with separate bounded executors

```java
@Configuration
@EnableAsync
public class AsyncConfig {

    @Bean("workerExecutor")
    public ThreadPoolTaskExecutor workerExecutor(
            SchedulerProperties props,
            MeterRegistry registry,
            ObservabilityTaskDecorator decorator) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        int concurrency = props.worker().concurrency();
        executor.setCorePoolSize(concurrency);
        executor.setMaxPoolSize(concurrency);
        executor.setQueueCapacity(concurrency * 2);
        executor.setThreadNamePrefix("scheduler-worker-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setTaskDecorator(decorator);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();

        ExecutorServiceMetrics.monitor(
            registry, executor.getThreadPoolExecutor(), "scheduler.worker");
        return executor;
    }

    @Bean("apiExecutor")
    public ThreadPoolTaskExecutor apiExecutor(
            MeterRegistry registry,
            ObservabilityTaskDecorator decorator) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("scheduler-api-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setTaskDecorator(decorator);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        executor.initialize();

        ExecutorServiceMetrics.monitor(
            registry, executor.getThreadPoolExecutor(), "scheduler.api");
        return executor;
    }
}
```

Scheduling executors (`outboxRelay`, `promotion`, `recovery`) are best implemented with `@Scheduled(fixedDelay=...)` on a small dedicated `TaskScheduler`, not with `@Async`. They are periodic and must never overlap themselves. `fixedDelay` guarantees the next run starts after the previous run completes.

`@Async` rules:

- Always name the executor: `@Async("apiExecutor")`.
- Never use it for request-critical work.
- Never call an `@Async` method from within the same bean; the proxy is bypassed.
- Do not let exceptions escape silently; provide an `AsyncUncaughtExceptionHandler`.
- Use the task decorator to propagate MDC and tracing context.

### 9.7 Observability task decorator

```java
@Component
public class ObservabilityTaskDecorator implements TaskDecorator {
    @Override
    public Runnable decorate(Runnable task) {
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        return () -> {
            Map<String, String> previous = MDC.getCopyOfContextMap();
            try {
                if (mdc != null) {
                    MDC.setContextMap(mdc);
                }
                task.run();
            } finally {
                if (previous != null) {
                    MDC.setContextMap(previous);
                } else {
                    MDC.clear();
                }
            }
        };
    }
}
```

For tracing, use Spring Framework's `ContextPropagatingTaskDecorator` or Micrometer's context propagation support. Verify that spans created in the reader thread are correctly parented when work runs on a worker thread.

### 9.8 Virtual threads

If evaluating Java 25 virtual threads:

```yaml
spring:
  threads:
    virtual:
      enabled: true
```

Guardrails:

- Virtual threads remove thread scarcity but not downstream capacity limits. Keep `scheduler.worker.concurrency` and provider rate limits.
- Avoid `synchronized` around blocking I/O; prefer `ReentrantLock`.
- Re-test Pinning behavior with JFR.
- Do not enable virtual threads and a huge unbounded executor simultaneously.

### 9.9 JPA and batching notes

- Use application-assigned UUIDs. `IDENTITY` generation disables insert batching.
- Keep `order_inserts` and `order_updates` enabled.
- Verify batching with `org.hibernate.SQL` logging in a test profile; do not enable SQL logging in production.
- `open-in-view=false` means the controller must not rely on lazy associations. Map entities to DTOs inside the service transaction.
- `generate_statistics=false` avoids per-session statistics overhead.
- For bulk state transitions, prefer JPQL/SQL `UPDATE ... WHERE` or a `JdbcTemplate` batch; do not load thousands of entities to update them.

### 9.10 Pool sizing relationship

```
required DB connections ≈ API concurrent requests touching DB
                        + outbox relay batch (serialized)
                        + worker concurrency
                        + recovery/scheduler tasks
```

Start with 20 connections, monitor `hikaricp_connections_pending`, and adjust. Do not set the pool larger than the database can serve; more connections can reduce throughput.

---

## 10. Observability Instrumentation

### 10.1 Metric catalog

Label rules:

- Allowed labels: `type`, `outcome`, `error_class`, `shard`, `queue`, `consumer`, `operation`.
- Forbidden labels: `job_id`, `client_id`, `application_id`, `payload`, `error_message`, `url`, any unbounded value.
- Bound `error_class` to a fixed enum or exception simple name allow-list.

| Micrometer name | Prometheus name | Type | Labels | Purpose |
|---|---|---|---|---|
| `scheduler.jobs.submitted` | `scheduler_jobs_submitted_total` | Counter | `type` | Submit volume |
| `scheduler.job.submit.duration` | `scheduler_job_submit_duration_seconds` | Timer | `type` | Submit latency |
| `scheduler.idempotency.hits` | `scheduler_idempotency_hits_total` | Counter | — | Replayed submissions |
| `scheduler.outbox.pending` | `scheduler_outbox_pending` | Gauge | — | Relay backlog |
| `scheduler.outbox.relay.duration` | `scheduler_outbox_relay_duration_seconds` | Timer | — | Relay latency |
| `scheduler.outbox.relay.failures` | `scheduler_outbox_relay_failures_total` | Counter | `error_class` | Relay errors |
| `scheduler.queue.depth` | `scheduler_queue_depth` | Gauge | `queue` (`scheduled`,`ready`,`dlq`) | Queue size |
| `scheduler.queue.oldest.age` | `scheduler_queue_oldest_age_seconds` | Gauge | `queue` | Oldest item age |
| `scheduler.jobs.promoted` | `scheduler_jobs_promoted_total` | Counter | `shard` | Promotion volume |
| `scheduler.schedule.lag` | `scheduler_schedule_lag_seconds` | Timer/Histogram | `shard` | Due-to-ready delay |
| `scheduler.leader` | `scheduler_leader` | Gauge | `shard` | 1 if this instance leads |
| `scheduler.leader.changes` | `scheduler_leader_changes_total` | Counter | `shard` | Leadership churn |
| `scheduler.leader.renew.failures` | `scheduler_leader_renew_failures_total` | Counter | `shard` | Lease problems |
| `scheduler.jobs.started` | `scheduler_jobs_started_total` | Counter | `type` | Claimed jobs |
| `scheduler.jobs.succeeded` | `scheduler_jobs_succeeded_total` | Counter | `type` | Successful jobs |
| `scheduler.jobs.failed` | `scheduler_jobs_failed_total` | Counter | `type`,`error_class` | Failed attempts |
| `scheduler.jobs.dead` | `scheduler_jobs_dead_total` | Counter | `type` | DLQ transitions |
| `scheduler.job.execution` | `scheduler_job_execution_seconds` | Timer | `type`,`outcome` | Execution latency |
| `scheduler.job.end.to.end` | `scheduler_job_end_to_end_seconds` | Timer | `type` | Submit-to-terminal latency |
| `scheduler.worker.in.flight` | `scheduler_worker_in_flight` | Gauge | — | Concurrency usage |
| `scheduler.jobs.reclaimed` | `scheduler_jobs_reclaimed_total` | Counter | `reason` | Crash recovery |
| `scheduler.jobs.stale.updates` | `scheduler_jobs_stale_updates_total` | Counter | `transition` | Zombie write detection |
| `scheduler.retries` | `scheduler_retries_total` | Counter | `type` | Retry volume |
| `scheduler.reconcile.repairs` | `scheduler_reconcile_repairs_total` | Counter | `reason` | Drift repairs |
| `scheduler.dlq.replayed` | `scheduler_dlq_replayed_total` | Counter | — | Operator recovery |
| `scheduler.cron.duplicates` | `scheduler_cron_duplicates_total` | Counter | — | Cron dedupe |
| `scheduler.redis.errors` | `scheduler_redis_errors_total` | Counter | `operation` | Redis failures |
| `scheduler.db.transition.failures` | `scheduler_db_transition_failures_total` | Counter | `transition` | Unexpected DB failures |
| `hikaricp.connections.pending` | `hikaricp_connections_pending` | Gauge | `pool` | DB saturation |
| `lettuce.command.completion` | `lettuce_command_completion_seconds` | Timer | `command` | Redis latency (opt-in) |
| `jvm.gc.pause` | `jvm_gc_pause_seconds` | Timer | `cause`,`action` | GC pressure |
| `jvm.memory.used` | `jvm_memory_used_bytes` | Gauge | `area`,`id` | Heap/native usage |
| `executor.*` | `executor_*` | Gauge | `name` | Thread-pool saturation |

### 10.2 Instrumentation code

```java
@Component
public class SchedulerMetrics {
    private final MeterRegistry registry;

    public void recordSubmitted(String type) {
        Counter.builder("scheduler.jobs.submitted")
            .tag("type", type)
            .register(registry)
            .increment();
    }

    public void recordExecution(String type, String outcome, long durationMs) {
        Timer.builder("scheduler.job.execution")
            .tag("type", type)
            .tag("outcome", outcome)
            .register(registry)
            .record(Duration.ofMillis(durationMs));
    }

    public void recordPromotion(int count, long maxLagMs) {
        Counter.builder("scheduler.jobs.promoted")
            .tag("shard", String.valueOf(shard))
            .register(registry)
            .increment(count);
        registry.timer("scheduler.schedule.lag", "shard", String.valueOf(shard))
            .record(Duration.ofMillis(maxLagMs));
    }
}
```

Gauges must be registered once and read a live value. Do not register a new gauge inside a hot loop.

```java
Gauge.builder("scheduler.outbox.pending", outboxRepository, repo -> repo.countByStatus("PENDING"))
    .register(registry);
```

### 10.3 Queue depth and oldest age

- Scheduled depth: `ZCARD scheduled:{s}`.
- Ready depth: `XLEN ready:{s}`.
- Ready unclaimed depth: `XPENDING ready:{s} workers` summary.
- DLQ depth: `XLEN dlq:{s}`.
- Oldest scheduled due age: `now - min score` from `ZRANGE scheduled:{s} 0 0 WITHSCORES`.
- Oldest ready age: parse `enqueued_at` from `XRANGE ready:{s} - + COUNT 1`.

Sample these on a fixed interval (for example every 15 s) rather than per request. Limit `XRANGE`/`ZRANGE` calls.

### 10.4 Structured logging

Logback JSON encoder configuration should emit:

```json
{
  "timestamp": "2026-11-04T10:15:30.123Z",
  "level": "WARN",
  "service": "scheduler-worker",
  "instance": "worker-7c9d4b6f8-2",
  "version": "1.4.2",
  "traceId": "3f9a1c2d4e5f6071",
  "spanId": "a1b2c3d4e5f60718",
  "jobId": "0b3f5e6a-7f4e-4f85-9d6c-1a2b3c4d5e6f",
  "jobType": "WEBHOOK",
  "generation": 3,
  "attempt": 2,
  "workerId": "worker-7c9d4b6f8-2",
  "event": "job.retry.scheduled",
  "outcome": "RETRYING",
  "durationMs": 1032,
  "errorClass": "HttpTimeoutException"
}
```

MDC keys to populate:

- `jobId`, `jobType`, `generation`, `attempt`, `workerId`, `event`, `errorClass`.
- Clear MDC in a `finally` block to prevent leakage between pooled thread tasks.

Never log:

- Full payloads or request bodies.
- Authorization headers, tokens, cookies.
- Personal data.
- Full third-party responses.
- Raw SQL with parameter values in production.

### 10.5 Tracing

Create spans for:

| Span | Attributes |
|---|---|
| `job.submit` | `job.type`, `job.scheduled_at`, `client.id` (hashed or internal) |
| `outbox.relay` | `outbox.batch_size`, `job.id` count |
| `job.promote` | `promotion.batch_size`, `promotion.max_lag_ms`, `shard` |
| `job.execute` | `job.id`, `job.type`, `job.generation`, `job.attempt` |
| `job.retry` | `job.type`, `job.attempt`, `retry.delay_ms` |
| `job.reconcile` | `reconcile.scanned`, `reconcile.repaired` |

Use Micrometer Observation API or `@Observed` with an `ObservedAspect`. Ensure trace context propagates through `workerExecutor` and HTTP clients. Sampling should be head-based in v1 (for example 10%) with tail sampling only if the volume justifies it.

### 10.6 Health indicators

Built-in:

- `db` (DataSource)
- `redis` (Spring Data Redis)
- `diskSpace`
- `ping`

Custom readiness:

```java
@Component("consumerGroup")
public class ConsumerGroupHealthIndicator implements HealthIndicator {
    // Implementation outline:
    // 1. Run XINFO GROUPS ready:{s} through StringRedisTemplate.
    // 2. Require a group named "workers".
    // 3. Return UP with group name, consumer count, and lag when present.
    // 4. Return DOWN when the group is missing or Redis is unreachable.
    // Keep the check short; do not call XRANGE or scan the stream.
}
```

Rules:

- Do not call external APIs from liveness or readiness.
- Do not make Redis mandatory for API readiness if the API can still durably accept jobs; instead expose a degraded detail. The API only needs PostgreSQL on the submit path.
- Worker readiness requires the consumer group and a running reader loop.
- Scheduler readiness requires leadership capability (lease reachable), not necessarily leadership itself.

### 10.7 Prometheus scrape configuration

```yaml
scrape_configs:
  - job_name: distributed-job-scheduler
    metrics_path: /actuator/prometheus
    scrape_interval: 15s
    static_configs:
      - targets:
          - scheduler-api:8080
          - scheduler-core:8080
          - scheduler-worker:8080
```

If thousands of pods are expected, use Kubernetes service discovery and relabeling rather than static targets.

### 10.8 Alert rules

```yaml
groups:
  - name: scheduler
    rules:
      - alert: SchedulerNoLeader
        expr: sum(scheduler_leader) == 0
        for: 30s
        labels:
          severity: critical
        annotations:
          summary: "No active scheduler leader"
          runbook: "https://runbooks.example.com/scheduler/no-leader"

      - alert: SchedulerPromotionLagHigh
        expr: histogram_quantile(0.95, rate(scheduler_schedule_lag_seconds_bucket[5m])) > 5
        for: 10m
        labels:
          severity: critical
        annotations:
          summary: "Scheduling lag p95 is above 5s"
          runbook: "https://runbooks.example.com/scheduler/promotion-lag"

      - alert: SchedulerReadyBacklog
        expr: scheduler_queue_depth{queue="ready"} > 10000
        for: 10m
        labels:
          severity: warning
        annotations:
          summary: "Ready queue backlog is high"
          runbook: "https://runbooks.example.com/scheduler/backlog"

      - alert: SchedulerOutboxBacklog
        expr: scheduler_outbox_pending > 1000
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "Outbox relay is falling behind"
          runbook: "https://runbooks.example.com/scheduler/outbox"

      - alert: SchedulerDLQGrowth
        expr: increase(scheduler_jobs_dead_total[10m]) > 5
        for: 1m
        labels:
          severity: warning
        annotations:
          summary: "Dead jobs are increasing"
          runbook: "https://runbooks.example.com/scheduler/dlq"

      - alert: SchedulerFailureRateHigh
        expr: |
          sum(rate(scheduler_jobs_failed_total[5m]))
          /
          clamp_min(sum(rate(scheduler_jobs_started_total[5m])), 1)
          > 0.10
        for: 10m
        labels:
          severity: critical
        annotations:
          summary: "Job failure ratio is above 10%"
          runbook: "https://runbooks.example.com/scheduler/failure-rate"

      - alert: SchedulerReclaimSpike
        expr: increase(scheduler_jobs_reclaimed_total[10m]) > 20
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "Pending reclaims are elevated"
          runbook: "https://runbooks.example.com/scheduler/reclaims"

      - alert: SchedulerStaleUpdates
        expr: increase(scheduler_jobs_stale_updates_total[10m]) > 10
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "Stale worker updates detected"
          runbook: "https://runbooks.example.com/scheduler/stale-updates"

      - alert: SchedulerDBPoolSaturated
        expr: hikaricp_connections_pending > 5
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "Database connection pool has waiting requests"
          runbook: "https://runbooks.example.com/scheduler/db-pool"

      - alert: SchedulerRedisErrors
        expr: sum(rate(scheduler_redis_errors_total[5m])) > 1
        for: 5m
        labels:
          severity: critical
        annotations:
          summary: "Redis operations are failing"
          runbook: "https://runbooks.example.com/scheduler/redis"
```

Thresholds are starting points. Calibrate against the load test and normal traffic.

### 10.9 Dashboards

Minimum panels:

**Overview**

- Active leader (stat)
- Ready queue depth and oldest age
- Scheduling lag p50/p95/p99
- Jobs submitted/started/succeeded/failed per minute
- DLQ depth and dead-job rate
- Outbox pending

**API**

- Request rate by endpoint/status
- Submit latency percentiles
- 4xx/5xx ratio
- Idempotency replay count
- Payload reject count

**Dispatch**

- ZSET size, stream length, DLQ length
- Promotion rate and batch size
- Promotion lag heatmap
- Leader changes and renewal failures
- Outbox relay duration and failures

**Workers**

- In-flight jobs and executor queue depth
- Execution rate by type
- Execution duration percentiles by type/outcome
- Retries by type
- Reclaims and stale updates
- End-to-end latency

**Infrastructure**

- Hikari active/idle/pending
- Redis command latency, memory, evictions
- JVM heap, GC pause, CPU, thread count
- Pod restarts and readiness

### 10.10 Metric cardinality review

Before merging a metric:

1. List every label and its expected value count.
2. Reject IDs, URLs, error messages, and unbounded strings.
3. Cap `type` and `error_class` with enums.
4. Review `lettuce_command_completion` and HTTP URI labels; use templates, not raw paths.
5. Check Prometheus cardinality monthly.

---

## 11. Security Implementation Details

| Control | Implementation |
|---|---|
| Authentication | Spring Security OAuth2 resource server or mTLS |
| Authorization | `ROLE_OPERATOR` for DLQ/replay; client scope for submit/query |
| Idempotency scope | Unique `(client_id, idempotency_key)` |
| Payload limit | `spring.servlet.multipart.max-request-size` and a request filter; reject >64 KB |
| JSON depth | Configure Jackson stream constraints; reject deeply nested payloads |
| SSRF | Allow-list hosts and schemes; resolve DNS and reject private/link-local IPs; disable redirects or revalidate each hop |
| Timeouts | Connect/read timeouts on every client |
| Secrets | Environment or secrets manager; never in `payload` or logs |
| Redis ACL | Dedicated user with only required commands (`ZADD`, `ZRANGEBYSCORE`, `ZREM`, `HSET`, `HGET`, `XADD`, `XREADGROUP`, `XACK`, `XAUTOCLAIM`, `XGROUP`, `EVAL`, `EVALSHA`, `GET`, `SET`, `PEXPIRE`, `INCR`) |
| PostgreSQL role | Separate migration role and runtime role; runtime has DML only |
| Audit | Log DLQ replay, cancel, and reschedule with actor identity |
| Dependency scanning | OWASP Dependency-Check or equivalent in CI |

Webhook SSRF validation sequence:

1. Parse URL and allow only `https` (optionally `http` in local profiles).
2. Reject credentials in the URL.
3. Resolve the host; reject loopback, private, link-local, multicast, and metadata ranges.
4. Re-check after redirects; prefer disabling redirects.
5. Re-resolve immediately before the request to reduce DNS rebinding risk.

---

## 12. Test Design

### 12.1 Unit tests

- `RetryPolicy`: attempts 1..N, cap, jitter bounds, no negative delay.
- State transitions: allowed and forbidden transitions.
- Error classification: retryable vs permanent.
- Webhook SSRF validation: allowed and blocked addresses.
- `WorkerService`: success, retry, dead, and stale-message transitions.
- Payload validation and size limits.
- Redis key construction includes the correct hash tag.

### 12.2 Integration tests (Testcontainers)

- Flyway migration applies cleanly.
- Submit commits job + outbox atomically.
- Duplicate idempotency key returns one job.
- Outbox relay writes hash and ZSET; duplicate relay is idempotent.
- Promotion Lua moves due jobs and leaves future jobs untouched.
- Leader Lua renewal succeeds only for the owner.
- Claim SQL allows only one concurrent winner for the same generation.
- Success/retry/dead SQL transitions respect generation and status.
- `XAUTOCLAIM` test: kill the consumer, reclaim, repair.
- Reconciler repairs a deleted ZSET entry and a missing hash.
- Cron unique constraint prevents duplicate fire time.

### 12.3 Concurrency tests

- Two threads call `claim` for the same job; exactly one succeeds.
- Two promotion scripts run with different leader tokens; only the current owner promotes.
- A stale worker tries to mark success after a newer generation; zero rows updated.
- Cancel during execution; the worker result is discarded.
- Retry and success race; only one transition wins.

### 12.4 Failure-injection tests

- Kill a worker after the external call but before the DB update; verify retry and idempotency behavior.
- Kill a worker after the DB success but before `XACK`; verify reclaim acks and does not re-execute.
- Restart Redis; verify reconciliation rebuilds scheduled state.
- Kill the leader; verify failover within the lease TTL.
- Pause PostgreSQL; verify jobs remain pending and recover.
- Return 429/500 from a stub provider; verify backoff, jitter, and DLQ.

### 12.5 Load tests

Measure:

- Submit throughput and p95/p99 latency.
- Drain rate with 10k–100k queued jobs.
- Scheduling lag distribution.
- Worker utilization and queue depth.
- DB and Redis saturation.
- Behavior at 2x expected peak.

Use k6 or Gatling with a stub provider that can simulate latency and errors. Record results in the plan's load-test report.

---

## 13. Operational Runbook Snippets

### 13.1 Is the leader present?

```bash
redis-cli GET "scheduler:leader:{0}"
redis-cli PTTL "scheduler:leader:{0}"
```

### 13.2 Queue state

```bash
redis-cli ZCARD "scheduled:{0}"
redis-cli XLEN "ready:{0}"
redis-cli XLEN "dlq:{0}"
redis-cli XPENDING "ready:{0}" workers
redis-cli ZRANGE "scheduled:{0}" 0 0 WITHSCORES
```

### 13.3 Outbox backlog

```sql
SELECT status, count(*)
FROM outbox
GROUP BY status;

SELECT id, job_id, attempts, last_error
FROM outbox
WHERE status = 'PENDING'
ORDER BY id
LIMIT 20;
```

### 13.4 Stuck `RUNNING` jobs

```sql
SELECT id, type, attempts, generation, locked_until
FROM jobs
WHERE status = 'RUNNING'
  AND locked_until < now()
ORDER BY locked_until
LIMIT 50;
```

### 13.5 DLQ inspection

```bash
redis-cli XRANGE "dlq:{0}" - + COUNT 10
```

### 13.6 Replay a job

Use the operator endpoint, not direct SQL:

```bash
curl -X POST "$API/api/v1/dlq/$JOB_ID/replay" \
  -H "Authorization: Bearer $OPERATOR_TOKEN"
```

Direct SQL replay is an emergency-only procedure and must be followed by a reconciler run.

### 13.7 Drift check

Compare a sample:

```sql
SELECT id, status, generation, attempts, scheduled_at
FROM jobs
WHERE status IN ('SCHEDULED','RETRYING')
ORDER BY scheduled_at
LIMIT 100;
```

For each row, verify `ZSCORE scheduled:{0} <id>` and `HGET job:{0}:<id> generation`. Missing entries are repaired by the reconciler.

---

## 14. Implementation Checklist

- [ ] Flyway V1 creates `jobs`, `outbox`, `job_executions`, indexes, and constraints.
- [ ] Submit path is transactional and idempotent.
- [ ] Outbox relay uses `SKIP LOCKED` and idempotent Redis writes.
- [ ] Leader election uses a lease and token-checked promotion.
- [ ] Promotion is a single short Lua script.
- [ ] Consumer group is created idempotently.
- [ ] Worker pool is bounded with an explicit rejection policy.
- [ ] Claim, success, retry, and dead transitions use generation guards.
- [ ] Retry uses exponential backoff with jitter and error classification.
- [ ] Pending reclaim uses `XAUTOCLAIM` and repairs state from PostgreSQL.
- [ ] Reconciler rebuilds Redis and never overwrites PostgreSQL.
- [ ] Cron uses `UNIQUE(cron_id, fire_time)`.
- [ ] DLQ replay is authorized, audited, and idempotent.
- [ ] All external calls have timeouts and idempotency keys.
- [ ] Metrics follow the catalog and cardinality policy.
- [ ] Logs are structured and redacted.
- [ ] Traces cover submit, relay, promote, execute, retry, and reconcile.
- [ ] Health probes separate liveness from dependency readiness.
- [ ] Dashboards and alerts are linked to runbooks.
- [ ] Load, soak, and chaos tests pass.

---

## 15. Open Decisions

| Decision | Options | Recommendation |
|---|---|---|
| Persist `READY` in PostgreSQL | No / batch update after promotion | No; treat it as dispatch state |
| Idempotency fingerprint check | Return existing job / compare request hash | Compare hash for strict semantics |
| DLQ storage | Redis Stream / PostgreSQL table | Redis Stream with DB status; add DB DLQ table if retention is required |
| Worker concurrency model | Platform threads / virtual threads | Platform threads with bounded pool in v1; evaluate virtual threads |
| Outbox relay | Polling / CDC | Polling in v1; CDC when relay load becomes measurable |
| Redis topology | Sentinel / Cluster | Sentinel in v1; Cluster when sharding is required |
| Sharding | Single shard / N shards | Single logical shard with shard-tagged keys; enable N shards when promotion becomes a bottleneck |
| Replay idempotency key | Per job / per generation | Per job for provider dedupe, unless the provider requires a new key per attempt |
