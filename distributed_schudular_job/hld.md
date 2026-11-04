# High-Level Design (HLD) — Distributed Job Scheduler

**Status:** Draft  
**Last updated:** 2026-11-04  
**Stack:** Java 25, Spring Boot 4.1.2, PostgreSQL, Redis, springdoc/OpenAPI, Prometheus, Grafana
**Related documents:** [arch.md](./arch.md) · [plan.md](./plan.md) · [lld.md](./lld.md) · [swagger.md](./swagger.md)

---

## 1. Purpose and Scope

This HLD describes the production architecture for a distributed job scheduler that supports immediate, delayed, and recurring jobs. PostgreSQL is the durable source of truth; Redis is the fast, rebuildable dispatch layer. Workers execute jobs at least once, with idempotency and generation guards to make retries safe.

The design prioritizes:

- No loss of accepted jobs.
- Bounded, predictable load on downstream APIs.
- Safe recovery from worker, leader, Redis, and database failures.
- Full operational visibility through metrics, logs, traces, and alerts.

Detailed algorithms and schemas are in `lld.md`; design rationale and scenario walkthroughs are in `arch.md`.

### 1.1 Goals

| Goal | Measure |
|---|---|
| Durable ingestion | Accepted jobs survive process, Redis, and leader failure |
| Correct dispatch | No duplicate promotion, no lost due jobs |
| Safe execution | At-least-once with idempotent side effects |
| Predictable throughput | Worker concurrency bounded by configuration and downstream quotas |
| Operability | SLOs, dashboards, and actionable alerts for every failure mode |
| Maintainability | Clear component boundaries; no unnecessary infrastructure |

### 1.2 Non-goals for v1

- Exactly-once side effects at external providers.
- Multi-region active/active writes.
- Sub-100 ms scheduling precision at very large scale.
- Tenant-level priority and quota enforcement.
- A user-facing UI.

---

## 2. System Context

```
                    +----------------------+
                    |      API Clients     |
                    |  apps / services /   |
                    |      operators       |
                    +----------+-----------+
                               |
                               | HTTPS + Idempotency-Key
                               v
                    +----------------------+
                    |   Load Balancer      |
                    +----------+-----------+
                               |
             +-----------------+-----------------+
             |                                   |
             v                                   v
   +-------------------+               +-------------------+
   |  Scheduler API    |               |  Scheduler API    |
   |  (stateless xN)   |               |  (stateless xN)   |
   +---------+---------+               +---------+---------+
             |                                   |
             +----------------+------------------+
                              |
                              | JDBC (one transaction: jobs + outbox)
                              v
             +--------------------------------------+
             |        PostgreSQL (primary)          |
             |  jobs | outbox | job_executions      |
             |  cron definitions | idempotency keys  |
             +------------------+-------------------+
                              ^
                              | SKIP LOCKED poll
                              |
             +----------------+-------------------+
             |         Outbox Relay               |
             +----------------+-------------------+
                              |
                              | HSET + ZADD (idempotent)
                              v
             +--------------------------------------+
             |        Redis (Sentinel/Cluster)      |
             |  scheduled ZSET | job HASH           |
             |  ready STREAM   | dlq STREAM          |
             |  leader lease                       |
             +----+----------------------------+----+
                  ^                            |
                  | atomic Lua promotion       | XREADGROUP
                  |                            v
        +---------+---------+        +----------------------+
        | Scheduler Leader  |        |   Worker Pool        |
        | (lease + epoch)   |        |   (consumer group)   |
        +-------------------+        +----------+-----------+
                                                |
                                                | bounded concurrency,
                                                | timeouts, idempotency
                                                v
                                     +----------------------+
                                     |  External Systems    |
                                     |  webhooks / APIs     |
                                     +----------------------+

        +----------------------------------------------------+
        | Observability: Micrometer -> Prometheus -> Grafana  |
        | Logs -> Loki/ELK   Traces -> Tempo/Jaeger           |
        | Alerts -> Alertmanager -> on-call                   |
        +----------------------------------------------------+
```

---

## 3. Logical Components

| Component | Responsibility | State |
|---|---|---|
| **Scheduler API** | Accept jobs, validate requests, enforce idempotency, query status, cancel/reschedule | Stateless |
| **PostgreSQL** | Durable source of truth for job state, outbox, execution history, cron definitions | Durable |
| **Outbox Relay** | Read committed outbox rows and write dispatch state to Redis | Stateless |
| **Redis** | Time-ordered scheduling index, ready stream, job hash, DLQ, leader lease | Rebuildable cache/dispatch |
| **Scheduler Leader** | Promote due jobs from ZSET to ready stream using atomic Lua | Lease holder |
| **Workers** | Consume stream messages, execute adapters, update state, ack/retry/DLQ | Stateless |
| **Pending Reclaimer** | Reclaim idle stream messages from crashed workers | Stateless |
| **Reconciler** | Repair divergence between PostgreSQL and Redis | Stateless |
| **DLQ Replay Tool** | Re-submit dead jobs safely with audit | Operator tool |
| **Observability Stack** | Collect metrics, logs, traces; evaluate alerts | Supporting |
| **Secrets/Config** | Credentials, endpoints, quotas, feature flags | External |

### 3.1 Component boundaries

- The API never talks to Redis on the submission path. It only writes PostgreSQL.
- The outbox relay is the only component that creates initial Redis dispatch state.
- Only the leader promotes due jobs; workers never scan the ZSET.
- Workers update PostgreSQL before acknowledging Redis messages.
- Recovery components own all automatic state repair.

---

## 4. Data Ownership and Storage Model

### 4.1 PostgreSQL

PostgreSQL owns the authoritative state:

- Job identity, type, payload, schedule, attempts, generation, status.
- Outbox rows that bridge the database and Redis.
- Execution history for audit and troubleshooting.
- Cron definitions and fire-time uniqueness.

### 4.2 Redis

Redis owns only rebuildable dispatch state:

- `scheduled` ZSET: job IDs scored by scheduled time.
- `job:{id}` hash: payload and mutable scheduling metadata.
- `ready` STREAM: due jobs awaiting a worker; consumer group provides delivery tracking.
- `dlq` STREAM: failed jobs awaiting operator action.
- `scheduler:leader`: lease key.

If Redis is lost, the reconciler rebuilds dispatch state from PostgreSQL. Some jobs may execute twice, which is acceptable under at-least-once semantics.

---

## 5. Core Flows

### 5.1 Submit

1. Client sends `POST /api/v1/jobs` with an `Idempotency-Key`.
2. API validates the request.
3. API opens one PostgreSQL transaction:
   - Insert the job with `status=SCHEDULED` and `generation=1`.
   - Insert an outbox row with `status=PENDING`.
   - Commit.
4. API returns `202 Accepted` with `jobId` and `status`.
5. The outbox relay later writes `HSET job:{id}` and `ZADD scheduled` idempotently.

The submission latency is independent of Redis availability.

### 5.2 Dispatch

1. The outbox relay polls pending rows with `FOR UPDATE SKIP LOCKED`.
2. For each row, it writes the job hash and adds the job to the scheduled ZSET.
3. It marks the outbox row `SENT`.
4. The leader runs a promotion cycle every second:
   - Reads due job IDs from the ZSET.
   - Appends them to the ready stream.
   - Removes them from the ZSET.
   - All steps run in one Lua script.

### 5.3 Execute

1. A worker reads from the ready stream with `XREADGROUP`.
2. It conditionally transitions the job to `RUNNING`, guarded by `generation`.
3. It invokes the adapter for the job type with a timeout and idempotency key.
4. On success, it updates PostgreSQL to `SUCCEEDED`, best-effort updates the job hash, and acknowledges the stream message.
5. On failure, it computes backoff, transitions to `RETRYING`, updates Redis, and acknowledges.
6. On exhausted attempts, it transitions to `DEAD`, best-effort updates the job hash, appends to the DLQ stream, and acknowledges.

### 5.4 Recover

| Failure | Detection | Recovery |
|---|---|---|
| Worker crash | Message idle in PEL | `XAUTOCLAIM` after visibility timeout |
| Zombie worker | Generation mismatch | Conditional update rejected |
| Leader crash | Lease expiry | Another instance acquires the lease |
| Redis loss | Relay/promote errors or health check | Reconciler rebuilds from PostgreSQL |
| API crash after commit | Pending outbox row | Relay processes it later |
| Duplicate cron | Unique constraint | Second insert rejected |
| Poison job | Attempts exhausted | DLQ and alert |

---

## 6. Consistency and Delivery Semantics

- **Delivery:** at-least-once.
- **Execution:** idempotent adapters; stable idempotency keys for external calls.
- **State transitions:** conditional on `generation` and expected current status.
- **Dual writes:** solved by transactional outbox and idempotent Redis operations.
- **Drift:** repaired by periodic reconciliation.
- **Cron duplicates:** prevented by `UNIQUE(cron_id, fire_time)`.

There is no distributed transaction spanning PostgreSQL and Redis, and none is required.

---

## 7. Deployment Architecture

### 7.1 Runtime topology

```
Kubernetes cluster (or equivalent)
├── Deployment: scheduler-api        (2..N replicas, HPA on CPU/RPS)
├── Deployment: scheduler-core       (scheduler leader + outbox relay + recovery)
│     ├── replica 1 (leader)
│     └── replica 2 (hot standby)
├── Deployment: scheduler-worker     (N replicas, HPA on stream lag)
├── Job: Flyway migration            (runs before rollout)
├── PostgreSQL                       (managed primary + replica)
├── Redis                            (managed Sentinel or Cluster)
└── Observability
      ├── Prometheus + Alertmanager
      ├── Grafana
      └── Loki/ELK + Tempo/Jaeger
```

### 7.2 Role separation

Running the API, scheduler core, and workers as separate deployments provides:

- Independent scaling: API scales with request rate, workers with queue depth.
- Independent tuning: lazy initialization and JVM settings can differ by role.
- Fault isolation: a worker OOM does not take down job submission.
- Safer deploys: scheduler leadership moves independently of API rollout.

The `local` profile may combine all roles into one process for developer convenience.

### 7.3 Health probes

| Probe | Purpose | Dependencies |
|---|---|---|
| Liveness | Restart a wedged process | JVM only; no external calls |
| Readiness | Remove an instance from traffic | PostgreSQL required; Redis per role |
| Startup | Slow first boot | Application context initialized |

Worker readiness also checks that the consumer group exists and that the worker loop is accepting messages.

### 7.4 Graceful shutdown

- API: finish in-flight HTTP requests, then stop accepting.
- Scheduler: stop promotion/renewal loops; release the lease if possible.
- Workers: stop reading new messages, drain in-flight jobs up to the timeout, leave unacknowledged messages in the PEL for reclaim.
- Set Kubernetes `terminationGracePeriodSeconds` longer than the job timeout plus drain time.

---

## 8. Scaling Model

| Dimension | Strategy | Limit / Note |
|---|---|---|
| API throughput | Add stateless replicas | PostgreSQL write capacity is the limit |
| Worker throughput | Add worker replicas in the consumer group | Downstream API quotas and DB connections are the limit |
| Dispatch throughput | Shard ZSET/stream by key; one leader per shard | Single leader and single ZSET are the first bottleneck |
| Redis capacity | Sentinel for HA; Cluster for horizontal scale | Lua scripts must respect hash slots |
| PostgreSQL | Vertical scaling first, then read replicas for queries, then partitioning | Keep hot-path writes small |
| Scheduling precision | 1-second promotion cadence | Lower cadence increases Redis/DB load |
| Backlog handling | Add workers; apply submission backpressure if stream length crosses threshold | Do not let queues grow without alerts |

### 8.1 Backpressure

- API returns `429` when a configured queue-depth threshold is exceeded.
- Leader reduces promotion batch size when the ready stream is saturated.
- Workers use bounded queues and rejection policies; they never buffer unbounded work in JVM memory.
- Per-type concurrency limits prevent one job type from starving others.

---

## 9. Security

| Area | Control |
|---|---|
| API authentication | OAuth2/JWT or mTLS between trusted services |
| Authorization | Per-client job submission scope; operator role for DLQ replay |
| Idempotency | Client-supplied key, scoped and unique |
| Payload protection | Size limits, schema validation, no secrets in payloads |
| SSRF | Webhook executor allow-list, block private IP ranges, DNS re-resolution checks |
| Transport | TLS for PostgreSQL, Redis, and external APIs |
| Secrets | Secrets manager or Kubernetes secrets; never in code or logs |
| Logging | Redact tokens, personal data, and full payloads |
| Dependencies | Automated vulnerability scanning in CI |
| Redis | ACLs and network policies; no public exposure |
| Database | Least-privilege roles; migrations run under a separate role |

---

## 10. Observability and Monitoring Architecture

### 10.1 Pipeline

```
Spring Boot services
  ├── Micrometer metrics ──> /actuator/prometheus ──> Prometheus ──> Grafana
  │                                                   └──> Alertmanager ──> on-call
  ├── JSON logs ───────────> stdout ──> Loki/ELK ──> Grafana
  ├── Micrometer Tracing ──> OTLP ──> Tempo/Jaeger ──> Grafana
  └── Actuator health ─────> Kubernetes probes
```

### 10.2 What must be observable

| Question | Signal |
|---|---|
| Is the API accepting jobs? | Request rate, error rate, submit latency |
| Is work entering the dispatch layer? | Outbox pending count, relay duration, relay failures |
| Is work becoming ready on time? | Scheduled ZSET size, promotion rate, scheduling lag |
| Is there an active leader? | `scheduler_leader`, leader change count, lease renewal failures |
| Are workers keeping up? | Ready stream length, in-flight jobs, drain rate, backlog age |
| Are jobs succeeding? | Success/failure ratio, execution latency, retry rate, DLQ rate |
| Are failures being recovered? | Reclaimed messages, stale updates, reconcile repairs |
| Is infrastructure saturated? | Hikari active/pending, Redis latency, JVM heap/GC, CPU throttling |

### 10.3 SLOs

| SLI | Target | Window |
|---|---|---|
| API availability | 99.9% | 30 days |
| Submit latency p95 | ≤ 100 ms | 5 minutes |
| Submit latency p99 | ≤ 250 ms | 5 minutes |
| Scheduling lag p95 | ≤ 2 s | 5 minutes |
| Scheduling lag p99 | ≤ 5 s | 5 minutes |
| Job success ratio | ≥ 99% (excluding permanent downstream failures) | 1 hour |
| DLQ ratio | < 0.5% of terminal jobs | 1 hour |
| Worker crash recovery | ≤ 60 s | Per event |
| Leader failover | ≤ 15 s | Per event |
| Reconciliation drift | 0 after one cycle | Per cycle |

SLOs are starting targets and must be recalibrated after baseline load tests.

### 10.4 Dashboards

1. **System overview:** leader status, queue depth, jobs in/out, success ratio, scheduling lag, DLQ.
2. **API:** traffic, latency percentiles, status codes, validation rejects, idempotency hits.
3. **Dispatch:** outbox backlog, ZSET size, stream length, promotion rate, leader changes.
4. **Workers:** in-flight, throughput by type, execution latency, retries, reclaims, stale updates.
5. **Infrastructure:** connection pools, Redis memory/latency, JVM heap/GC, CPU throttling.
6. **Business:** jobs by type, end-to-end latency, terminal outcomes.

### 10.5 Alerts

| Alert | Condition | Severity | Action |
|---|---|---|---|
| No active leader | `sum(scheduler_leader) == 0` for 30 s | Critical | Check scheduler replicas and Redis lease |
| Promotion lag high | p95 lag > 5 s for 10 min | Critical | Check leader, Redis load, promotion errors |
| Ready backlog | Queue depth above threshold for 10 min | Warning/Critical | Add workers; check downstream latency |
| Outbox backlog | Pending rows above threshold for 5 min | Warning | Check relay and Redis availability |
| DLQ growth | Dead jobs increase above threshold in 10 min | Warning | Inspect dead jobs; replay or fix |
| High failure ratio | Failure ratio > 10% for 10 min | Critical | Check downstream, error classes, retries |
| Frequent reclaims | Reclaims above threshold in 10 min | Warning | Check worker crashes, GC, lease settings |
| Stale updates | Mismatch counter increasing | Warning | Check lease duration and long-running jobs |
| DB pool saturation | Pending connections above threshold for 5 min | Warning | Check slow queries and pool sizing |
| Redis errors | Error rate above threshold | Critical | Check failover, memory, network |
| Readiness failures | Multiple replicas unready | Critical | Check dependencies and recent deploys |

Every alert must link to a runbook section with diagnostic queries and remediation steps.

### 10.6 Logging and tracing

Structured JSON logs include:

- `timestamp`, `level`, `service`, `instance`, `version`
- `traceId`, `spanId`
- `jobId`, `jobType`, `generation`, `attempt`
- `event`, `durationMs`, `outcome`, `errorClass`

Do not log payloads, credentials, tokens, personal data, or full third-party responses.

Traces cover `job.submit`, `outbox.relay`, `job.promote`, `job.execute`, `job.retry`, and `job.reconcile`. Trace context must cross `@Async` boundaries and HTTP client calls.

### 10.7 Operational runbooks

Required runbooks:

- No active leader.
- Promotion lag or stuck scheduled queue.
- Outbox backlog.
- Ready-stream backlog or worker starvation.
- DLQ inspection and replay.
- Redis failover or data loss.
- PostgreSQL pool exhaustion or slow queries.
- Rolling deployment and rollback.
- Thundering herd or retry storm.

---

## 11. Spring Boot Runtime Architecture

### 11.1 Application roles

| Role | Bean profile | Startup priority | Lazy init |
|---|---|---|---|
| API | `api` | Fast | Optional, after canary |
| Scheduler core | `scheduler` | Correctness | No |
| Worker | `worker` | Correctness | No |

Critical scheduler and worker beans must initialize eagerly so that `@Scheduled` tasks and consumer-group bootstrap are registered. Lazy initialization may defer failures to first use and can prevent scheduled methods from being registered at all.

### 11.2 Runtime optimizations

| Optimization | Effect | Guardrail |
|---|---|---|
| Selective lazy initialization | Faster API startup | Never on scheduler/worker; readiness must exercise dependencies |
| Auto-configuration exclusions | Less context work | Only for unused auto-configs present on the classpath |
| Component scan narrowing | Less classpath scanning | Prefer package boundaries over regex filters |
| `open-in-view=false` | Explicit transactions; no view-time queries | Verify all required data is loaded in service layer |
| Hibernate batching | Fewer round trips for batch writes | Use assigned UUIDs; measure batch size |
| `generate_statistics=false` | Lower production overhead | Re-enable only temporarily for diagnosis |
| Jackson `non_null` | Smaller responses | Review client contracts before enabling |
| Separate bounded executors | Isolation between workloads | No unbounded queues; explicit rejection policy |
| Executor metrics | Visibility into saturation | Low-cardinality names only |
| Hikari/Lettuce tuning | Better pool utilization | Measure pending connections and command latency |
| Virtual threads (optional) | Cheaper blocking I/O | Still cap downstream concurrency with semaphores/rate limits |

Detailed configuration is in `lld.md` §9.

---

## 12. Key Design Decisions and Trade-offs

| Decision | Benefit | Cost |
|---|---|---|
| PostgreSQL as source of truth | Durable, transactional, queryable | Slower than Redis; not on the hot dispatch path |
| Redis for dispatch | Fast time index and stream semantics | Extra infrastructure; rebuildable but not authoritative |
| Transactional outbox | No dual-write loss | Relay latency and an extra table |
| Streams over Lists | Pending list enables crash recovery | More complex than `BRPOP` |
| Leader election | Avoids duplicate promotion work | Failover gap equal to lease TTL |
| Lua scripts | Atomic multi-step dispatch | Scripts block Redis while running |
| At-least-once + idempotency | Practical correctness | Duplicate side effects are possible without provider support |
| Generation guards | Stops zombie writers | Every write must carry generation |
| DLQ | Isolates poison jobs | Requires operator process and monitoring |
| Separate deployments by role | Independent scaling and isolation | More deployment objects and configuration |
| Polling outbox | Simple and reliable | Higher latency than CDC; acceptable at v1 scale |

---

## 13. Evolution Path

1. **Shard dispatch:** partition ZSET/streams (`{0..N-1}`) and run one leader per shard.
2. **CDC outbox:** replace polling with Debezium when relay latency or DB load matters.
3. **Priority queues:** `ready:high`, `ready:normal`, `ready:low` with weighted consumption.
4. **Per-tenant quotas:** token buckets and concurrency limits.
5. **Broker transport:** move to Kafka/RabbitMQ if multi-service consumption or replay becomes a requirement.
6. **Workflow engine:** adopt Temporal for long-running multi-step workflows.
7. **Multi-region:** active/passive first; active/active requires conflict-free job ownership and regional Redis topology.

Revisit the architecture only when measurements show a bottleneck; the current design is intentionally the simplest system that meets the reliability requirements.

---

## 14. Open Questions

| Question | Owner | Needed by |
|---|---|---|
| Which external job types are required in the first release? | Product | Phase 1 |
| What are the downstream rate limits per provider? | Integrations | Phase 3 |
| What is the maximum acceptable scheduling lag? | Product/SRE | Phase 2 |
| Is exactly-once required for any provider? | Product | Phase 3 |
| What is the expected peak submission rate and backlog size? | Product | Phase 2 |
| Which auth mechanism will clients use? | Security | Phase 1 |
| What log/metric retention is required? | SRE/Compliance | Phase 6 |
| Is Redis Sentinel sufficient, or is Cluster required at launch? | SRE | Phase 2 |
