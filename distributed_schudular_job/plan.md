# Implementation Plan — Distributed Job Scheduler (Spring Boot)

**Status:** Draft  
**Last updated:** 2026-11-04  
**Related documents:** [arch.md](./arch.md) · [hld.md](./hld.md) · [lld.md](./lld.md) · [mongodb-backed-nodejs-job-scheduler.md](./mongodb-backed-nodejs-job-scheduler.md)

---

## 1. Purpose

This document turns the architecture in `arch.md` into an executable delivery plan. It covers:

- The implementation sequence from an empty repository to a production-ready scheduler.
- The Spring Boot performance and runtime optimizations requested for this project.
- Metrics, observability, and monitoring work, including SLOs, dashboards, and alerts.
- Testing, load validation, rollout, and operational readiness.

The primary design is **Spring Boot + PostgreSQL + Redis**, as described in `arch.md`. The MongoDB/Node.js document is retained as a deliberately simpler alternative for small deployments and is not the target of this plan.

---

## 2. Scope

### 2.1 In scope

| Area | Included |
|---|---|
| Job ingestion | HTTP submission, delayed jobs, recurring jobs, idempotent submission |
| Durable state | PostgreSQL `jobs`, `outbox`, `job_executions` tables and migrations |
| Dispatch | Transactional outbox, Redis ZSET, Redis Stream, leader-elected promotion |
| Execution | Worker pool, consumer groups, per-job timeouts, adapter interface |
| Reliability | Retries with exponential backoff + jitter, DLQ, pending reclaim, generation guards, reconciliation |
| Operations | Metrics, structured logs, traces, health probes, dashboards, alerts, runbooks |
| Performance | Spring Boot startup/runtime tuning, bounded thread pools, JPA batching |
| Validation | Unit, integration, concurrency, load, and failure-injection tests |

### 2.2 Out of scope for v1

- Multi-region active/active deployment.
- Redis Cluster sharding beyond a design-ready key scheme (v1 runs one logical shard).
- Debezium/CDC-based outbox relay (polling relay is the v1 default).
- Workflow orchestration (Temporal/Cadence).
- A UI. The API and metrics endpoints are sufficient for v1.
- Multi-tenant quotas and priority streams (designed for, but deferred).

### 2.3 Assumptions

| Assumption | Value |
|---|---|
| Java version | Java 25 (virtual threads enabled; worker pool remains bounded) |
| Spring Boot | 4.1.2 |
| PostgreSQL | 15+ |
| Redis | 7+ (Streams, consumer groups, `XAUTOCLAIM`) |
| Deployment | Kubernetes or equivalent container platform |
| Observability | Micrometer, Actuator, Prometheus, Grafana, Alertmanager |
| API docs | springdoc-openapi + Swagger UI |
| Team size | 1–3 engineers |
| Delivery style | Two-week increments; every phase ends with a demonstrable outcome |

---

## 3. Delivery Principles

1. **Correctness before throughput.** Atomic promotion, generation guards, and recovery come before performance tuning.
2. **PostgreSQL is the source of truth.** Redis is a rebuildable dispatch index. Never store the only copy of a job in Redis.
3. **At-least-once with idempotent execution.** Do not claim exactly-once across an external API boundary.
4. **Bounded everything.** Bounded worker concurrency, bounded queues, bounded payloads, bounded retries, bounded metric cardinality.
5. **Instrument while building.** A phase is not complete until its metrics, logs, and failure modes are visible.
6. **Measure before optimizing.** Every Spring Boot tuning change needs a before/after measurement and a rollback path.
7. **No distributed transaction across PostgreSQL and Redis.** Use the outbox and reconciliation.

---

## 4. Work Breakdown Structure

### Phase 0 — Foundations (Week 1)

**Goal:** A runnable Spring Boot skeleton with local infrastructure, CI, and baseline observability.

| ID | Task | Deliverable |
|---|---|---|
| P0.1 | Create Maven project with Java 25 and Spring Boot 4.1.2 | Buildable service |
| P0.2 | Add PostgreSQL, Redis, and Flyway dependencies | Local stack definition |
| P0.3 | Add `docker-compose.yml` for PostgreSQL, Redis, Prometheus, Grafana | One-command local environment |
| P0.4 | Create base packages and configuration profiles: `local`, `test`, `prod` | Profile separation |
| P0.5 | Add Actuator, Micrometer Prometheus registry, and health probes | `/actuator/health`, `/actuator/prometheus` |
| P0.6 | Add CI pipeline: compile, unit tests, static analysis, container build | Green CI on `main` |
| P0.7 | Add structured JSON logging with trace and job context fields | Log schema v1 |
| P0.8 | Define error model and API response conventions | Shared error handling |

**Exit criteria**

- `./gradlew build` (or `mvn verify`) passes.
- `docker compose up` starts PostgreSQL, Redis, Prometheus, and Grafana.
- The service exposes liveness, readiness, and Prometheus endpoints.
- A trivial test verifies the application context and database migration.

---

### Phase 1 — Ingestion and Durable State (Week 1–2)

**Goal:** Accept jobs safely and durably before any dispatch exists.

| ID | Task | Deliverable |
|---|---|---|
| P1.1 | Implement `jobs`, `outbox`, and `job_executions` schemas with Flyway | V1 migration |
| P1.2 | Add indexes from `arch.md` plus an `idempotency_key` unique index | Index migration |
| P1.3 | Implement `POST /api/v1/jobs` with `@Transactional` job + outbox insert | Submit endpoint |
| P1.4 | Implement `GET /api/v1/jobs/{id}` | Status endpoint |
| P1.5 | Implement `Idempotency-Key` handling and duplicate-safe responses | Idempotent submission |
| P1.6 | Implement `POST /api/v1/jobs/{id}/cancel` and reschedule | Lifecycle endpoints |
| P1.7 | Enforce payload size, field validation, and scheduled-time validation | Request validation |
| P1.8 | Add submit-path metrics and logs | `scheduler_jobs_submitted_total`, latency histogram |

**Exit criteria**

- A submitted job and its outbox row are committed atomically.
- Replaying the same `Idempotency-Key` returns the original `jobId`.
- Validation failures return a stable `4xx` error shape.
- Submit-path metrics are visible in Prometheus.
- Integration tests run against real PostgreSQL via Testcontainers.

---

### Phase 2 — Redis Dispatch and Leader Election (Week 2–3)

**Goal:** Move due jobs from PostgreSQL-backed state into the Redis ready stream.

| ID | Task | Deliverable |
|---|---|---|
| P2.1 | Implement Redis key conventions and serialization | Key registry |
| P2.2 | Implement `OutboxRelay` with `FOR UPDATE SKIP LOCKED` batching | Outbox → Redis relay |
| P2.3 | Implement `HSET job:{id}` + `ZADD scheduled` idempotently | Dispatch state |
| P2.4 | Implement `LeaderElector` with `SET NX PX` and Lua renewal | Leader lease |
| P2.5 | Implement `PromotionService` using an atomic Lua script | ZSET → Stream promotion |
| P2.6 | Create the `ready` consumer group on startup (`XGROUP CREATE ... MKSTREAM`) | Consumer group bootstrap |
| P2.7 | Add dispatch metrics: outbox backlog, queue depth, promotion lag, leader state | Dispatch dashboards |
| P2.8 | Add a `local` profile toggle to run scheduler/worker in one process | Developer ergonomics |

**Exit criteria**

- A committed job reaches the `ready` stream without manual intervention.
- Only one instance promotes due jobs at a time.
- Killing the leader causes another instance to take over within the lease TTL.
- Outbox relay is idempotent under duplicate delivery.
- Promotion lag, queue depth, and leader status are observable.

---

### Phase 3 — Worker Execution (Week 3–4)

**Goal:** Execute jobs with bounded concurrency and correct state transitions.

| ID | Task | Deliverable |
|---|---|---|
| P3.1 | Implement `WorkerLoop` with `XREADGROUP` and consumer identity | Stream consumer |
| P3.2 | Implement a dedicated bounded `workerExecutor` | Concurrency control |
| P3.3 | Implement the guarded `RUNNING` transition with `generation` | Correct claim |
| P3.4 | Implement `JobExecutor` interface and adapter registry by `type` | Extensible execution |
| P3.5 | Implement HTTP webhook executor with connect/read timeouts | First adapter |
| P3.6 | Implement success path: external call → DB `SUCCEEDED` → `XACK` | Success handling |
| P3.7 | Implement per-job timeout and cancellation | Hung-job protection |
| P3.8 | Add execution metrics, worker in-flight gauge, and structured job logs | Worker observability |
| P3.9 | Add graceful shutdown: stop reads, drain in-flight, leave unacked messages pending | Safe deploys |

**Exit criteria**

- Jobs execute with concurrency capped by configuration.
- A slow external API cannot exhaust the process.
- Success updates are conditional on the current generation.
- Worker shutdown does not lose accepted jobs.
- Execution duration and outcome are visible per job type.

---

### Phase 4 — Reliability and Recovery (Week 4–5)

**Goal:** Handle failure without manual intervention or state corruption.

| ID | Task | Deliverable |
|---|---|---|
| P4.1 | Implement retry policy with exponential backoff and jitter | Retry calculation |
| P4.2 | Implement retry transition and Redis re-scheduling | Retry flow |
| P4.3 | Implement DLQ transition and Redis DLQ stream | Dead-letter flow |
| P4.4 | Implement `PendingReclaimer` using `XAUTOCLAIM` | Worker-crash recovery |
| P4.5 | Implement stale-result rejection using generation guards | Zombie-worker protection |
| P4.6 | Implement `Reconciler` to rebuild Redis from PostgreSQL | Drift repair |
| P4.7 | Implement recurring jobs with `UNIQUE(cron_id, fire_time)` | Cron deduplication |
| P4.8 | Add DLQ replay tool/endpoint with audit logging | Operator recovery |
| P4.9 | Add reliability metrics: reclaimed, stale updates, retries, dead jobs | Reliability dashboards |
| P4.10 | Write failure-injection tests for crash, Redis loss, and leader loss | Recovery evidence |

**Exit criteria**

- A killed worker's messages are reclaimed after the idle threshold.
- A zombie worker cannot overwrite a newer attempt.
- Redis data loss is repaired from PostgreSQL within the reconcile interval.
- Duplicate cron instances are rejected by the database.
- DLQ replay is possible without direct database edits.

---

### Phase 5 — Spring Boot Performance and Runtime Tuning (Week 5)

**Goal:** Improve startup, memory, and runtime efficiency without weakening correctness.

| ID | Task | Deliverable |
|---|---|---|
| P5.1 | Establish baseline startup time, RSS, request latency, and worker throughput | Baseline report |
| P5.2 | Decide lazy initialization policy per deployment role | Documented decision |
| P5.3 | Exclude only unused auto-configurations present on the classpath | Optimized application config |
| P5.4 | Tighten component scanning around actual packages | Scan configuration |
| P5.5 | Apply production JPA settings: `open-in-view=false`, batching, statistics off | `application-prod.yml` |
| P5.6 | Apply Jackson settings for smaller responses, with contract review | JSON configuration |
| P5.7 | Create separate bounded executors for API, worker, relay, promotion, and recovery | Async configuration |
| P5.8 | Add executor metrics, rejection handling, and graceful shutdown | Runtime visibility |
| P5.9 | Tune HikariCP and Lettuce pools against measured concurrency | Pool configuration |
| P5.10 | Evaluate virtual threads; keep downstream concurrency capped if enabled | Decision record |
| P5.11 | Re-run baseline and record improvements and regressions | Tuning report |

**Exit criteria**

- Startup and memory measurements exist for every deployment role.
- No critical bean is accidentally deferred by lazy initialization.
- No required auto-configuration is excluded.
- All executors have bounded queues and explicit rejection policies.
- JPA batching is verified with SQL logging in a test environment.
- Performance changes have a documented rollback path.

---

### Phase 6 — Metrics, Observability, and Monitoring (Week 5–6)

**Goal:** Make the system operable: every important state is measurable, every alert is actionable.

| ID | Task | Deliverable |
|---|---|---|
| P6.1 | Publish the metric catalog and naming conventions | Metric contract |
| P6.2 | Instrument API, outbox, promotion, workers, recovery, and DLQ | Application metrics |
| P6.3 | Add low-cardinality tags; ban job IDs, payloads, and raw error messages as tags | Cardinality policy |
| P6.4 | Add structured logs with `jobId`, `generation`, `attempt`, `workerId`, `traceId` | Log schema v2 |
| P6.5 | Add distributed tracing for submit, promote, execute, and retry paths | Trace coverage |
| P6.6 | Add custom health indicators for PostgreSQL, Redis, and consumer group state | Readiness checks |
| P6.7 | Build Grafana dashboards: overview, API, dispatch, workers, infrastructure | Dashboards |
| P6.8 | Define SLOs and Prometheus alert rules | Alert pack |
| P6.9 | Add Alertmanager routing and runbook links | On-call integration |
| P6.10 | Add a load-test dashboard and a chaos-test checklist | Operational validation |
| P6.11 | Document retention, scrape interval, and metric cardinality review | Observability runbook |

**Exit criteria**

- A single Grafana overview answers: is the system healthy, is work flowing, and where is it stuck?
- Every alert maps to a runbook entry and has an owner.
- No metric has unbounded label cardinality.
- Traces connect API submission to worker execution.
- A responder can triage a stuck queue without reading source code.

---

### Phase 7 — Hardening, Load, and Release (Week 6–7)

**Goal:** Prove the system under realistic and adversarial conditions, then release.

| ID | Task | Deliverable |
|---|---|---|
| P7.1 | Load test: 10k–100k queued jobs; measure drain rate and promotion lag | Load report |
| P7.2 | Soak test: sustained load for several hours; watch memory and connection pools | Soak report |
| P7.3 | Chaos test: kill worker, kill leader, restart Redis, pause PostgreSQL | Chaos report |
| P7.4 | Verify idempotency under duplicate execution and client retries | Correctness evidence |
| P7.5 | Security review: auth, SSRF, payload limits, secret handling, log redaction | Security checklist |
| P7.6 | Capacity plan: workers, DB connections, Redis memory, stream trimming | Capacity document |
| P7.7 | Write deployment runbook and rollback procedure | Runbook |
| P7.8 | Canary release, then full rollout | Production release |

**Exit criteria**

- Load test meets the agreed throughput and scheduling-lag targets.
- No job loss observed across injected failures.
- Duplicate side effects are prevented by idempotency keys or detected and documented.
- Rollback has been rehearsed.
- On-call has dashboards, alerts, and runbooks.

---

## 5. Milestones

| Milestone | Content | Target | Demo |
|---|---|---|---|
| M1 | Phases 0–1 | End of Week 2 | Submit and query a durable job |
| M2 | Phase 2 | End of Week 3 | Job flows from outbox to Redis stream |
| M3 | Phase 3 | End of Week 4 | Workers execute with bounded concurrency |
| M4 | Phase 4 | End of Week 5 | Crash, retry, DLQ, and reconciliation work |
| M5 | Phases 5–6 | End of Week 6 | Tuned runtime with dashboards and alerts |
| M6 | Phase 7 | End of Week 7 | Load and chaos reports; production release |

Dates are relative. Re-estimate after Phase 1 using actual team velocity.

---

## 6. Spring Boot Optimization Workstream

This workstream is part of Phase 5 but starts with measurement in Phase 0. Each optimization below includes its intended benefit and the guardrail that keeps it safe.

### 6.1 Lazy initialization

```java
@SpringBootApplication
public class Application {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(Application.class);
        app.setLazyInitialization(true);
        app.run(args);
    }
}
```

**Intended benefit:** faster startup by deferring bean creation.

**Guardrails:**

- Do not enable lazy initialization on scheduler or worker deployments. Scheduled beans and worker bootstrap beans may never be instantiated, so `@Scheduled` methods and consumer-group initialization may not run.
- If used on API deployments, mark critical infrastructure beans and all scheduled beans `@Lazy(false)`.
- Deferred failures move from startup to first request; readiness checks must exercise the database and Redis.
- Measure startup, first-request latency, and memory before and after. Revert if first-request latency is unacceptable.

**Decision:** default `false`; allow `true` only for the API role after a successful canary.

### 6.2 Auto-configuration exclusions

Use property-based exclusions so the build does not depend on classes that are not present:

```yaml
spring:
  autoconfigure:
    exclude:
      - org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration
      - org.springframework.boot.autoconfigure.quartz.QuartzAutoConfiguration
      - org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration
```

**Rules:**

- Exclude only auto-configurations whose dependencies are on the classpath but unused.
- Do **not** exclude `DataSourceAutoConfiguration`; this project uses JDBC/JPA.
- Do **not** exclude `SecurityAutoConfiguration`; the API is secured.
- Verify the exclusion list with a context-startup test for every profile.

### 6.3 Component scan optimization

```java
@ComponentScan(
    basePackages = "com.company.scheduler",
    excludeFilters = @ComponentScan.Filter(
        type = FilterType.REGEX,
        pattern = "com\\.company\\.scheduler\\.legacy\\..*"
    )
)
```

**Rules:** prefer explicit package boundaries over regex excludes. Remove legacy packages rather than permanently filtering them. Verify that no required bean disappears from the context.

### 6.4 Production profile

```yaml
spring:
  jpa:
    open-in-view: false
    properties:
      hibernate:
        jdbc:
          batch_size: 50
        order_inserts: true
        order_updates: true
        generate_statistics: false
        type:
          json_format_mapper: jackson3
  jackson:
    default-property-inclusion: non_null
    serialization:
      fail-on-empty-beans: false
```

**Notes:**

- `open-in-view: false` prevents lazy loading during view rendering and makes transaction boundaries explicit.
- Batching works best with assigned identifiers (UUID) rather than `IDENTITY` generation.
- `generate_statistics: false` avoids production logging overhead.
- Jackson 3 keeps date/time features in `DateTimeFeature` and writes ISO-8601 dates by default; do not set `spring.jackson.serialization.write-dates-as-timestamps` (it maps only to `SerializationFeature`).
- `non_null` is a wire-contract change. Confirm clients tolerate omitted fields before enabling.
- Tune `batch_size` with measured insert/update workloads; do not assume 50 is optimal.

### 6.5 Asynchronous processing and separate thread pools

Use explicit executors instead of a single shared pool:

| Executor | Purpose | Sizing | Queue | Rejection |
|---|---|---|---|---|
| `apiExecutor` | Optional fire-and-forget API side work | small | bounded | `AbortPolicy` |
| `workerExecutor` | Job execution | equals downstream concurrency budget | small, bounded | `CallerRunsPolicy` or explicit backpressure |
| `outboxRelayExecutor` | Outbox relay ticks | 1 | 1 | discard duplicate tick |
| `promotionExecutor` | Leader promotion ticks | 1 per shard | 1 | discard duplicate tick |
| `recoveryExecutor` | Pending reclaim and reconciliation | 1–2 | small | discard duplicate tick |

**Rules:**

- Never use unbounded `Executors.newCachedThreadPool()` or unbounded queues for job execution.
- `@Async` must specify the executor and must not be used for request-critical work; self-invocation does not cross the proxy.
- Add a `TaskDecorator` to propagate MDC and tracing context.
- Register executor metrics with Micrometer.
- Configure `setWaitForTasksToCompleteOnShutdown(true)` and a bounded await time.
- If virtual threads are enabled, keep a semaphore or rate limiter around external calls; virtual threads remove thread scarcity, not downstream capacity limits.

### 6.6 Pool sizing

- HikariCP: size for the total concurrent database operations, not the number of worker threads alone. Monitor `hikaricp_connections_pending`.
- Lettuce: use the shared native connection where possible; enable command latency metrics only with awareness of cardinality.
- Worker concurrency × retry concurrency must not exceed the third-party API quota.

---

## 7. Metrics, Observability, and Monitoring Workstream

### 7.1 Pillars

| Pillar | Tooling | Purpose |
|---|---|---|
| Metrics | Micrometer → Prometheus | SLOs, alerts, capacity |
| Logs | JSON logs → Loki/ELK | Debugging individual jobs |
| Traces | Micrometer Tracing → OTLP → Tempo/Jaeger | Cross-component latency |
| Health | Actuator probes | Kubernetes liveness/readiness |
| Profiling | JFR / async-profiler (on demand) | CPU and allocation investigation |

### 7.2 Metric groups to deliver

| Group | Examples |
|---|---|
| API | Submit count, submit latency, HTTP status, idempotency hits |
| Outbox | Pending rows, relay duration, relay failures |
| Dispatch | ZSET/stream depth, promotion count, promotion lag, leader state |
| Workers | In-flight, started, succeeded, failed, execution duration, retries |
| Recovery | Reclaimed messages, stale updates, reconcile repairs, DLQ depth |
| Infrastructure | Hikari pools, Redis command latency, JVM GC/heap, CPU, disk |
| Business | Jobs by type, terminal outcome ratio, end-to-end latency |

The full metric catalog, including Prometheus names and labels, is in `lld.md`.

### 7.3 SLO targets

| SLI | Target | Measurement |
|---|---|---|
| API availability | 99.9% monthly | Successful submit/query responses / total |
| Submit latency | p95 ≤ 100 ms, p99 ≤ 250 ms | HTTP server timer |
| Scheduling lag | p95 ≤ 2 s, p99 ≤ 5 s | `actual_promotion_time - scheduled_at` |
| Job success ratio | ≥ 99% excluding permanent downstream failures | Terminal outcomes |
| DLQ ratio | < 0.5% of terminal jobs | Dead jobs / terminal jobs |
| Worker crash recovery | ≤ 60 s | Pending reclaim time |
| Leader failover | ≤ 15 s | Time without an active leader |
| Reconciliation drift | 0 after one reconcile cycle | Drift check job |

Targets are starting points. Revise after two weeks of baseline data.

### 7.4 Dashboards to deliver

1. **Overview:** leader present, queue depth, promotion lag, jobs/min, failure ratio, DLQ rate, oldest due job.
2. **API:** request rate, latency percentiles, error codes, idempotency hits, payload rejects.
3. **Dispatch:** outbox backlog, scheduled ZSET size, ready stream length, promotion rate, leader changes.
4. **Workers:** in-flight jobs, execution rate, duration percentiles by type, retries, reclaims, stale updates.
5. **Infrastructure:** Hikari active/pending, Redis command latency and memory, JVM heap/GC, CPU throttling.
6. **Load test:** offered load vs drain rate vs lag, with failure injection markers.

### 7.5 Alerts to deliver

At minimum:

- No active scheduler leader for 30 s.
- Promotion lag p95 above 5 s for 10 min.
- Ready queue depth above capacity threshold for 10 min.
- Outbox pending backlog above threshold for 5 min.
- DLQ growth above threshold in 10 min.
- Worker failure ratio above 10% for 10 min.
- Frequent pending reclaims (possible crash loop or lease too short).
- Stale update mismatches increasing.
- PostgreSQL connection-pool saturation.
- Redis errors or failover events.
- Service unavailable or readiness failing across replicas.

Every alert must include severity, threshold rationale, and a runbook link.

### 7.6 Logging and tracing requirements

- JSON logs with stable fields: `timestamp`, `level`, `service`, `instance`, `traceId`, `spanId`, `jobId`, `generation`, `attempt`, `workerId`, `event`, `durationMs`, `errorClass`.
- Never log payloads, tokens, personal data, or raw external responses.
- Trace spans: `job.submit`, `outbox.relay`, `job.promote`, `job.execute`, `job.retry`, `job.reconcile`.
- Propagate trace context across `@Async` boundaries and external HTTP calls.

### 7.7 Operational readiness

- Runbooks: stuck queue, no leader, outbox backlog, DLQ replay, Redis failover, DB saturation, rolling deploy.
- On-call ownership and escalation path defined.
- Dashboards linked from alerts.
- Post-incident review template.

---

## 8. Test and Validation Plan

### 8.1 Test layers

| Layer | Scope | Tooling |
|---|---|---|
| Unit | Retry math, state transitions, adapters, validation | JUnit 5, AssertJ |
| Integration | PostgreSQL, Redis, Flyway, Lua scripts | Testcontainers |
| Concurrency | Claim races, generation guards, leader overlap | Multi-threaded integration tests |
| Contract | API request/response schema | springdoc OpenAPI at `/v3/api-docs`; Swagger UI at `/docs` |
| Failure injection | Worker kill, leader kill, Redis restart, DB pause | Toxiproxy, test profiles, chaos scripts |
| Load | Drain rate, latency, backlog behavior | k6 or Gatling |
| Soak | Memory leaks, pool exhaustion, log volume | Long-running load profile |
| Security | Auth, SSRF, payload limits, secrets, log redaction | Checklist plus targeted tests |

### 8.2 Critical test cases

1. Duplicate submit with the same idempotency key creates one job.
2. Concurrent promotion by two instances does not duplicate stream messages.
3. Two workers cannot both transition the same generation to `RUNNING`.
4. A stale worker cannot overwrite a newer result.
5. A killed worker's message is reclaimed after the idle threshold.
6. Retry delay grows exponentially and stays within the cap with jitter.
7. Exhausted retries move the job to `DEAD` and the DLQ exactly once from the state machine's perspective.
8. Redis flush is repaired by reconciliation without losing jobs.
9. Leader loss triggers failover within the lease window.
10. Duplicate cron fire times are rejected by the unique constraint.
11. Graceful shutdown leaves no unacked message lost.
12. Payload and log redaction rules hold under error paths.

---

## 9. Rollout Plan

1. **Local:** docker compose; all phases demonstrable.
2. **Staging:** production-like replicas; run load and chaos tests.
3. **Canary:** 10% of workers and one scheduler replica; watch promotion lag, failure ratio, reclaims.
4. **Full production:** progressive worker scaling; keep the previous image available for rollback.
5. **Post-release:** 48-hour heightened monitoring; review SLOs and alert noise.

Rollback triggers: sustained promotion lag, increasing DLQ rate, unrecoverable drift, or a deployment that breaks leader election.

---

## 10. Risks and Mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Redis data loss | Dispatch state missing | PostgreSQL truth + reconciliation; test Redis flush |
| Duplicate external side effects | Customer-visible errors | Idempotency keys, duplicate detection, generation guards |
| Zombie worker overwrites state | Corrupt job state | Generation-conditional updates; alert on mismatches |
| Leader failover gap | Delayed dispatch | Lease tuning; promotion is idempotent; alert on no leader |
| Outbox relay backlog | Jobs delayed | `SKIP LOCKED` batching; backlog metric and alert |
| Worker pool exhaustion | Throughput collapse | Bounded queues, per-job timeouts, backpressure |
| Downstream rate limits | Retry storm | Concurrency caps per type, jittered backoff, circuit breaker |
| Database hotspot | Slow writes | Index review, batch updates, partition history, scale vertically first |
| Metric cardinality explosion | Prometheus instability | Tag policy; no IDs or raw errors as labels |
| Lazy init hides startup failure | Late production failure | Keep scheduler/worker eager; readiness exercises dependencies |
| Auto-config exclusion breaks wiring | Context failure | Property-based exclusions; startup tests per profile |
| Unbounded async work | OOM / thread exhaustion | Explicit executors with bounded queues and rejection policies |
| JPA batching not effective | No performance gain | Assigned UUIDs, SQL logging, batch-size measurement |
| Payload contract change from `non_null` | Client breakage | Contract review before enabling |

---

## 11. Definition of Done

A phase is done only when all of the following are true:

- Code is merged with tests and passes CI.
- Database migrations are forward-only, tested, and reviewed.
- New behavior has metrics and structured logs.
- Failure modes have a documented recovery path.
- Dashboards and alerts are updated for new signals.
- Runbook entries exist for new operational actions.
- No new unbounded queue, thread pool, retry loop, or label cardinality was introduced.
- The demo scenario for the phase succeeds in staging.
- `arch.md`, `hld.md`, and `lld.md` remain consistent with the implementation.

---

## 12. Traceability

| Requirement | Design | Implementation phase | Verification |
|---|---|---|---|
| FR1 submit job | `arch.md` §2, §7; `lld.md` §4 | P1 | API integration test |
| FR2 delayed jobs | ZSET scheduling | P2 | Delayed-job test |
| FR3 recurring jobs | Unique `(cron_id, fire_time)` | P4 | Duplicate-cron test |
| FR4 execute jobs | Worker + adapter | P3 | Adapter integration test |
| FR5 retry with backoff | Retry policy + jitter | P4 | Retry unit/integration test |
| FR6 DLQ | DLQ stream + `DEAD` state | P4 | DLQ transition test |
| FR7 query status | `GET /jobs/{id}` | P1 | API contract test |
| FR8 cancel/reschedule | Generation bump + ZSET removal | P1/P4 | Lifecycle test |
| FR9 metrics | Metric catalog | P6 | Prometheus scrape test |
| NFR1 durability | PostgreSQL + outbox | P1–P2 | Redis flush recovery test |
| NFR2 at-least-once | Streams + PEL + reclaim | P3–P4 | Worker kill test |
| NFR3 consistency | Outbox + reconciliation | P2, P4 | Drift test |
| NFR4 availability | Leader election + replicas | P2 | Leader kill test |
| NFR5 scalability | Consumer groups + stateless API | P3 | Load test |
| NFR6 performance | Bounded pools + tuning | P5 | Load report |
| NFR7 concurrency correctness | Lua + generation guards | P2–P4 | Race tests |
| NFR8 observability | Metrics, logs, traces | P6 | Dashboard/alert review |
| NFR9 fault tolerance | Recovery paths | P4 | Chaos tests |
| NFR10 maintainability | Package boundaries, docs | All | Code review |
