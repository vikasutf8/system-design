# Distributed Job Scheduler: Architecture Guide (Basic to Advanced)

Stack: Spring Boot (Java), PostgreSQL, Redis (ZSET, Hash, Stream, Lua), Prometheus.
(The diagram labels say "Go", but the same design maps 1:1 to Spring Boot. See section 8.)

---

## 0. Basics first: vocabulary you must know

| Term | Simple meaning |
|---|---|
| **Job** | A unit of work to run later or in the background. Example: "call this webhook at 10:00", "send email", "generate report". |
| **Scheduler** | The component that decides *when* a job becomes ready to run. |
| **Worker** | A process/thread that actually *runs* the job. |
| **Queue** | A line of jobs waiting for a worker. |
| **Delayed job** | A job that must run at a future time (`scheduled_at`). |
| **Cron job** | A recurring job ("every day at 9 AM"). Each recurrence is one *instance*. |
| **Retry / Backoff** | If the job fails, try again after a wait. Exponential backoff = wait 1s, 2s, 4s, 8s... |
| **Jitter** | Random extra delay so 1000 failed jobs do not all retry at the same millisecond (thundering herd). |
| **DLQ (Dead Letter Queue)** | Parking place for jobs that failed too many times. A human or tool inspects them. |
| **Idempotent** | Running the same job twice gives the same final result as once. Critical, see 0.1. |
| **Leader election** | Many scheduler instances run, but only ONE should do the "promote due jobs" work at a time. |
| **Lease / TTL** | Leader holds a lock that auto-expires (e.g. 10s). It must renew it. If it dies, lock expires and someone else takes over. |
| **Atomic** | All-or-nothing, no other client can see a half-finished state. Lua scripts in Redis give this. |
| **Outbox pattern** | Write the "to-do message" into the DB in the *same transaction* as the business data, then a separate relay ships it to Redis. Solves the dual-write problem. |
| **Reconciliation** | A periodic checker that compares DB (truth) with Redis (cache/dispatch) and fixes differences. |
| **p95 / p99** | 95% / 99% of requests were faster than this latency. |

### 0.1 Delivery guarantees (most important concept)

- **At-most-once**: job runs 0 or 1 times. Can be lost. Bad for important work.
- **At-least-once**: job runs 1 or more times. Never lost, but may duplicate.
- **Exactly-once**: impossible in a truly distributed system in general. You *simulate* it with **at-least-once delivery + idempotent execution + generation/state guards**.

This project is **at-least-once with guards**. Everything in the design (outbox, pending reclaim, generation guards) exists to make this safe.

### 0.2 The Redis data structures used

| Structure | Used for | Why it fits |
|---|---|---|
| **Sorted Set (ZSET)** | Waiting/delayed jobs. `member = job_id`, `score = scheduled_at (epoch ms)` | Sorted by time automatically. `ZRANGEBYSCORE -inf now` returns exactly the due jobs in O(log N + M). |
| **Hash** | `job:{id}` payload, attempts, generation, status | Keeps big payload out of the ZSET so the index stays small and fast. |
| **Stream** | Ready queue | Append-only log with **consumer groups**: each message goes to exactly one worker in the group, with ack, pending list, and reclaim. |
| **Lua script** | Claim, ack, retry, DLQ move | Redis runs a script single-threaded, so multi-step logic is atomic. |

---

## 1. Functional Requirements (FR) and Non-Functional Requirements (NFR)

### 1.1 Functional Requirements: *what* the system does

| ID | Requirement |
|---|---|
| FR1 | Client can **submit a job** via HTTP (payload, type, `scheduled_at` or immediate) and get a `jobId` back. |
| FR2 | Support **delayed/scheduled** jobs (run at a future time). |
| FR3 | Support **recurring (cron)** jobs. |
| FR4 | Workers **execute** the job logic (e.g. HTTP webhook). |
| FR5 | **Retry** failed jobs with exponential backoff + jitter, up to `maxAttempts`. |
| FR6 | Move permanently failed jobs to a **DLQ**. |
| FR7 | Client can **query status** of a job (PENDING, SCHEDULED, RUNNING, SUCCEEDED, RETRYING, DEAD). |
| FR8 | (Optional) **Cancel / reschedule** a job. |
| FR9 | Expose **metrics** (queue depth, latency, failures). |

### 1.2 Non-Functional Requirements: *how well* it does it

| ID | Quality | Target / How this design meets it |
|---|---|---|
| NFR1 | **Durability** | No accepted job is lost, even if Redis dies. PostgreSQL is the source of truth + outbox. |
| NFR2 | **Reliability / At-least-once** | Streams + ack + pending reclaim; retries; DLQ. |
| NFR3 | **Consistency** | DB and Redis converge (outbox + reconciliation). No duplicate cron instances (unique constraint). |
| NFR4 | **Availability / No single point of failure** | Multiple scheduler instances with leader election; multiple workers; leader crash is auto-recovered by lease expiry. |
| NFR5 | **Scalability** | Add workers horizontally (consumer group). Add API nodes behind a load balancer. |
| NFR6 | **Performance** | API p95 ~19 ms, p99 ~22 ms in your local test. Scheduling precision around 1 second. |
| NFR7 | **Correctness under concurrency** | Lua atomicity, generation guards, idempotent state transitions. |
| NFR8 | **Observability** | Prometheus metrics from API, scheduler, workers. |
| NFR9 | **Fault tolerance** | Worker crash, Redis restart, leader crash, DB-Redis gap are all handled (section 3). |
| NFR10 | **Maintainability** | No heavy framework; small number of clear components. |

---

## 2. Example: what happens (big picture)

Example: client says *"call https://shop.com/hook in 5 minutes"*.

```
1. Client --HTTP--> API Server
2. API opens ONE Postgres transaction:
       INSERT job (status=SCHEDULED, scheduled_at=now+5m, generation=1)
       INSERT outbox (job_id, status=PENDING)
   COMMIT  -> API returns {jobId} immediately (fast!)
3. Outbox relay (background) reads PENDING outbox rows:
       HSET job:{id} payload...,  ZADD scheduled <scheduled_at> <id>
   marks outbox row SENT
4. Scheduler LEADER every ~1s:
       finds due ids in ZSET (score <= now) -> XADD to stream -> removes from ZSET   (one Lua script)
5. Worker (consumer group) XREADGROUP gets message -> executor runs HTTP call
6. Success -> Lua ACK + mark SUCCEEDED (DB + Redis)
   Failure -> compute backoff, ZADD back to ZSET with new time (retry)
   Retries exhausted -> move to DLQ
```

Three zones in the diagram:

1. **Ingest zone**: Client, API, PostgreSQL, Outbox. Priority = *never lose a job*.
2. **Dispatch zone**: Scheduler, Redis (ZSET + Stream + Lua). Priority = *speed + atomicity*.
3. **Execution zone**: Worker pool, Executor, DLQ. Priority = *run safely, retry, isolate failures*.

---

## 3. Step-by-step execution in ALL state scenarios

### 3.1 Job state machine

```
            +-----------+
 submit --> | SCHEDULED | (in PG + in Redis ZSET)
            +-----+-----+
                  | leader promotes (ZSET -> Stream)
                  v
            +-----------+
            |   READY   | (in Stream, waiting for a worker)
            +-----+-----+
                  | worker claims (XREADGROUP)
                  v
            +-----------+   success   +-----------+
            |  RUNNING  | ----------> | SUCCEEDED |
            +-----+-----+             +-----------+
                  | failure
          attempts < max?
            yes /       \ no
               v         v
         +----------+  +------+
         | RETRYING |  | DEAD | (DLQ)
         +----+-----+  +------+
              | backoff time reached -> back to SCHEDULED (generation+1)
```

Also: `CANCELLED` (from SCHEDULED/READY/RETRYING).

### 3.2 Scenario A: Happy path (immediate job)

1. API: tx(INSERT job + INSERT outbox) -> 202/200 with `jobId`.
2. Relay: `HSET` payload + `ZADD scheduled now id`.
3. Leader (<=1s): Lua `promote` moves due ids to Stream.
4. Worker: `XREADGROUP GROUP workers w1 COUNT n BLOCK 2000 STREAMS ready >`.
5. Worker sets status RUNNING (`UPDATE ... WHERE status IN (READY,SCHEDULED) AND generation=:g`).
6. Executor runs logic.
7. Worker marks SUCCEEDED (`WHERE generation=:g`), then `XACK`.

### 3.3 Scenario B: Delayed job
Same as A, but step 2 uses `scheduled_at = future`. The job sits in the ZSET until `score <= now`. Nothing else touches it. This is the whole point of a ZSET.

### 3.4 Scenario C: Job fails, retry available
1. Executor throws / non-2xx.
2. Worker computes `delay = min(cap, base * 2^attempt) + random(0..jitter)`.
3. Lua script atomically: `HINCRBY attempts`, `HINCRBY generation`, `ZADD scheduled (now+delay) id`, `XACK` the stream message.
4. DB: `status=RETRYING/SCHEDULED, attempts+1, generation+1, next_run=...`.
5. Later the leader promotes it again, and it repeats.

### 3.5 Scenario D: Retries exhausted -> DLQ
1. `attempts >= maxAttempts`.
2. Lua: `XADD dlq ...`, `XACK` original, set status DEAD.
3. DB: `status=DEAD, last_error=...`.
4. Metric `jobs_dead_total++`, alert fires. A human can **replay** from DLQ (re-submit with new generation).

### 3.6 Scenario E: Worker crashes mid-job
Problem: message was delivered but never ACKed. It sits in the stream's **Pending Entries List (PEL)** forever.
Solution: a recovery loop runs `XAUTOCLAIM ready workers <newWorker> <min-idle-ms=60000> 0-0 COUNT n`. Messages idle longer than the threshold are reassigned to a live worker and re-executed.
Consequence: the job may run twice (partial first run). So **executor must be idempotent** (use `jobId` + `generation` as idempotency key when calling external systems).

### 3.7 Scenario F: Stale execution (the "zombie worker" problem)
A worker is slow (GC pause, network), looks dead, job is reclaimed by worker B and finishes. Worker A wakes up and tries to mark the job as done/failed.
Fix: **generation guard**. Every state update is conditional:
```sql
UPDATE jobs SET status='SUCCEEDED'
WHERE id=:id AND generation=:myGeneration AND status='RUNNING';
```
If 0 rows updated, the result is stale, so discard it. Same check is inside the Lua scripts.

### 3.8 Scenario G: Redis restarts / loses data
Redis is NOT the source of truth. The reconciliation job:
1. Query Postgres: `status IN (SCHEDULED, READY, RETRYING, RUNNING-expired)`.
2. For each missing in Redis, rebuild `HSET` + `ZADD` using the DB values.
3. Ready-but-unclaimed stream entries are re-added as SCHEDULED with `now` as time.
   Result: queue is rebuilt. Some jobs may run again, which is acceptable under at-least-once.

### 3.9 Scenario H: API commits to DB, crashes before Redis write (dual-write problem)
Without outbox: job exists in DB, never in Redis, so it is lost forever.
With outbox: the outbox row was committed in the *same transaction*. The relay finds PENDING rows and pushes them to Redis later. `ZADD` and `HSET` are idempotent, so retries are safe.

### 3.10 Scenario I: Scheduler leader crashes
1. Leader key `SET scheduler:leader <nodeId> NX PX 10000`. Leader renews every ~3s with a Lua script (`if GET == me then PEXPIRE`).
2. Leader dies, so no renewal, and after 10s the key expires.
3. Another instance wins `SET NX` and becomes leader. At most ~10s delay in promotion; no job is lost because ZSET still holds everything.
4. **Ownership check**: if the old leader wakes up (paused), its renewal Lua fails because the value differs, so it must stop promoting immediately. Promotion itself is idempotent (ZREM + XADD in one Lua), so a brief overlap does not duplicate jobs.

### 3.11 Scenario J: Cron job duplicates
Two schedulers both compute "next run = 09:00" and try to create instance. DB unique constraint `UNIQUE(cron_id, fire_time)` makes the second insert fail harmlessly. Exactly one instance exists.

### 3.12 Scenario K: Poison job (always crashes the worker)
It cycles through retries with growing backoff, then lands in DLQ after `maxAttempts`. Add an executor **timeout** so a hung job cannot block a worker forever.

### 3.13 Scenario L: Cancel / reschedule
`UPDATE ... SET status=CANCELLED, generation=generation+1`. Any in-flight copy now has an old generation, so its result is dropped. Remove from ZSET via Lua.

### 3.14 Failure summary table

| Failure | Detection | Recovery | Guarantee kept |
|---|---|---|---|
| API crash after DB commit | Outbox PENDING | Relay replays | No loss |
| Redis down | Relay/promote errors | Retry; reconcile after restart | No loss (DB truth) |
| Worker crash | PEL idle time | XAUTOCLAIM | At-least-once |
| Zombie worker | generation mismatch | Discard write | No corrupt state |
| Leader crash | Lease TTL expiry | New election | Availability |
| Duplicate cron | Unique constraint | Insert rejected | No double fire |
| Job always fails | attempts >= max | DLQ | Isolation |

---

## 4. Data model

### PostgreSQL (source of truth)
```sql
CREATE TABLE jobs (
  id UUID PRIMARY KEY,
  type VARCHAR(64) NOT NULL,
  payload JSONB NOT NULL,
  status VARCHAR(16) NOT NULL,        -- SCHEDULED, READY, RUNNING, RETRYING, SUCCEEDED, DEAD, CANCELLED
  scheduled_at TIMESTAMPTZ NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  max_attempts INT NOT NULL DEFAULT 5,
  generation BIGINT NOT NULL DEFAULT 1,
  last_error TEXT,
  cron_id UUID,
  fire_time TIMESTAMPTZ,
  created_at TIMESTAMPTZ DEFAULT now(),
  updated_at TIMESTAMPTZ DEFAULT now(),
  UNIQUE (cron_id, fire_time)          -- prevents duplicate cron instances
);
CREATE INDEX idx_jobs_status_time ON jobs(status, scheduled_at);

CREATE TABLE outbox (
  id BIGSERIAL PRIMARY KEY,
  job_id UUID NOT NULL,
  generation BIGINT NOT NULL,
  status VARCHAR(8) NOT NULL DEFAULT 'PENDING',  -- PENDING / SENT
  created_at TIMESTAMPTZ DEFAULT now()
);
CREATE INDEX idx_outbox_pending ON outbox(status, id);

CREATE TABLE job_executions (
  id BIGSERIAL PRIMARY KEY,
  job_id UUID, generation BIGINT, attempt INT,
  started_at TIMESTAMPTZ, finished_at TIMESTAMPTZ,
  result VARCHAR(16), error TEXT
);
```

### Redis keys
```
scheduled            ZSET   member=jobId  score=scheduled_at_ms
job:{jobId}          HASH   payload, attempts, generation, status
ready                STREAM fields: job_id, gen        (consumer group: "workers")
dlq                  STREAM failed jobs
scheduler:leader     STRING nodeId  (TTL lease)
```

---

## 5. Why this specific design (decision by decision)

| Decision | Reason | Trade-off |
|---|---|---|
| **PostgreSQL as source of truth** | ACID, durable, queryable, supports unique constraints | Slower than Redis, so not used on the hot dispatch path |
| **Redis for dispatch** | Microsecond ops, perfect data structures for time + queue | Memory-based; can lose data, hence DB backup |
| **ZSET for delayed jobs** | Natural time index; range query by score | Needs polling (leader checks every ~1s) |
| **Hash separate from ZSET** | Small index, update payload/status without touching ordering | Two keys to keep consistent (Lua handles it) |
| **Stream + consumer group over List** | A List `BRPOP` removes the item. If the worker dies, the job is gone. Streams keep it pending until ACK and allow reclaim | Slightly more complex API |
| **Lua scripts** | Multi-key atomic logic without distributed locks | Keep scripts short; they block Redis while running |
| **Leader election** | Avoid every scheduler promoting the same jobs; reduces duplicate work | Failover gap equal to lease TTL |
| **Transactional outbox** | Fixes the dual-write problem (DB + Redis cannot share a transaction) | Extra table and relay; slight delay |
| **Reconciliation** | Self-healing if Redis loses data or outbox misses something | Periodic DB scan cost |
| **Generation guard** | Stops stale/zombie writers from corrupting state | Every write must carry generation |
| **Exponential backoff + jitter** | Protects the failing downstream service, avoids thundering herd | Longer total latency for failing jobs |
| **DLQ** | Poison jobs do not block healthy ones; operators can inspect | Needs monitoring and a replay process |
| **Unique constraint for cron** | Strongest, simplest dedupe; DB enforces it | Needs deterministic (cron_id, fire_time) |

---

## 6. Alternatives and a better HLD

### 6.1 Alternatives

| Option | Good | Bad / when to choose |
|---|---|---|
| **Quartz Scheduler (JDBC clustered)** | Mature, cron built-in, Spring integration, DB row locks for clustering | DB polling = lower throughput; heavy tables. Choose for simple Java apps. |
| **ShedLock + @Scheduled** | Tiny, easy "only one instance runs" | Not a job queue (no retries/DLQ). |
| **Redis-based: Redisson, JobRunr, db-scheduler** | Ready-made, tested | Less learning; less control. Choose for production speed. |
| **Kafka** | Huge throughput, replayable log, partitions | No native delayed messages (you need delay topics or a separate timer). Good as the *transport* at big scale. |
| **RabbitMQ (delayed-message plugin / TTL+DLX)** | Real broker semantics, DLQ built-in | Delay plugin limits; ops cost. |
| **AWS SQS (+ delay up to 15 min), EventBridge Scheduler, Step Functions** | Fully managed, zero ops | Cloud lock-in; limited custom logic. |
| **Temporal / Cadence** | Durable workflows, retries, timers, history, exactly-once-ish workflow semantics | New infra and learning curve. Best for long multi-step workflows. |
| **Postgres-only queue (`FOR UPDATE SKIP LOCKED`)** | One system, transactional with business data, very simple, good to ~thousands jobs/sec | DB load grows; no sub-second push. A strong simplification for many teams. |

### 6.2 Improvements to your HLD (what a staff engineer would add)

1. **Sharding for scale**: partition the ZSET (`scheduled:{0..N-1}` by `hash(jobId) % N`) with one leader per shard (or leader-per-shard lease). A single ZSET and single leader are bottlenecks above roughly tens of thousands of promotions per second.
2. **Redis Cluster hash tags**: use `{shard}` in key names so Lua scripts touching multiple keys stay on one slot.
3. **Redis HA**: Sentinel or Cluster with replication; note that async replication can lose acked writes on failover, so reconciliation stays essential. Consider `WAIT` or AOF `everysec`.
4. **Fencing tokens for leader**: leader election with a Redis lease is *not* perfectly safe under long pauses. Include a monotonically increasing token (`INCR leader:epoch`) in promote scripts and reject lower epochs. For strict correctness use ZooKeeper/etcd, or rely on idempotent promotion (which you have).
5. **Visibility timeout in the DB**: store `locked_until` for RUNNING jobs so reconciliation can reclaim jobs even if Redis PEL is lost.
6. **Executor timeouts and heartbeats**: long jobs extend their lease (`XCLAIM` to self or heartbeat column) so they are not stolen mid-run.
7. **Rate limiting / concurrency limits per tenant or job type**: prevent one noisy tenant from starving others (priority streams: `ready:high`, `ready:normal`, `ready:low`).
8. **Idempotency key on the API**: `Idempotency-Key` header so client retries do not create duplicate jobs.
9. **Outbox via CDC (Debezium)** instead of polling, to cut latency and DB load at large scale.
10. **Execution history partitioning / TTL**: archive `job_executions` monthly.
11. **Security**: auth on API, payload size limits, SSRF protection in webhook executor (allow-list hosts), secrets not stored in payload.
12. **Backpressure**: if the stream length passes a threshold, the API returns 429 or leader slows promotion.

### 6.3 Improved HLD (text)

```
Clients -> LB -> API (stateless xN, idempotency key)
                  | (1 tx: jobs + outbox)
                  v
             PostgreSQL (primary + replica)  <---- Reconciler (periodic)
                  |
            Outbox Relay (SKIP LOCKED / CDC)
                  v
   Redis Cluster / Sentinel (sharded by {shard})
     scheduled:{s}  ZSET     job:{id} HASH
     ready:{s}:{prio} STREAM  dlq STREAM
                  ^
   Scheduler leader per shard (lease + fencing epoch, Lua promote)
                  |
   Worker pools (consumer groups, per-type/priority, XAUTOCLAIM, timeouts, heartbeats)
                  |
   Executors -> external systems (idempotency keys, circuit breaker)
   Metrics: Micrometer -> Prometheus -> Grafana + alerts
```

---

## 7. Implementation plan in Spring Boot (do it in this order)

**Phase 1: Basic**
1. Entities `Job`, `Outbox`; Flyway migrations (section 4).
2. `POST /jobs`, `GET /jobs/{id}` with `@Transactional` insert of job + outbox.

**Phase 2: Redis dispatch**
3. Use Spring Data Redis (Lettuce) `StringRedisTemplate`.
4. `OutboxRelay` (`@Scheduled(fixedDelay=500)`): `SELECT ... WHERE status='PENDING' ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED`, push to Redis, mark SENT.
5. `SchedulerService` with leader check, calls promote Lua script every second.

**Phase 3: Workers**
6. Create consumer group once: `XGROUP CREATE ready workers $ MKSTREAM`.
7. `WorkerLoop` threads (`ExecutorService`): `XREADGROUP`, run, ack.
8. Retry/DLQ Lua scripts.

**Phase 4: Reliability**
9. `PendingReclaimer` (`XAUTOCLAIM`), `Reconciler`, generation guards, cron with unique constraint.

**Phase 5: Observability and load test**
10. Micrometer counters/timers/gauges (`queue_depth`, `jobs_succeeded`, `jobs_failed`, `jobs_dead`, `job_latency`), `/actuator/prometheus`, k6 or JMeter.

### Key code sketches

**Promote Lua (atomic)**
```lua
-- KEYS[1]=scheduled, KEYS[2]=ready stream
-- ARGV[1]=nowMs, ARGV[2]=batch, ARGV[3]=leaderEpoch (optional fencing)
local ids = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, ARGV[2])
for _, id in ipairs(ids) do
  local gen = redis.call('HGET', 'job:' .. id, 'generation') or '1'
  redis.call('XADD', KEYS[2], '*', 'job_id', id, 'gen', gen)
  redis.call('ZREM', KEYS[1], id)
end
return #ids
-- NOTE: in Redis Cluster, dynamic key names like 'job:'..id break slot rules; pass keys or use hash tags.
```

**Leader renew Lua**
```lua
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('PEXPIRE', KEYS[1], ARGV[2])
else
  return 0
end
```

**Backoff with jitter (Java)**
```java
long delayMs = Math.min(capMs, baseMs * (1L << attempt));
delayMs = delayMs / 2 + ThreadLocalRandom.current().nextLong(delayMs / 2 + 1); // "equal jitter"
```

**Guarded state update (JPA / SQL)**
```java
@Modifying
@Query("update Job j set j.status = :to where j.id = :id and j.generation = :gen and j.status = :from")
int transition(UUID id, long gen, Status from, Status to);   // 0 rows => stale, ignore
```

---

## 8. Mapping the diagram (Go) to your Spring Boot code

| Diagram box | Spring Boot equivalent |
|---|---|
| Go API Server | `@RestController` + `@Service` + `@Transactional` |
| Transactional Outbox | `outbox` table + `OutboxRelay` `@Scheduled` |
| Reconciliation | `@Scheduled` `ReconciliationService` |
| Scheduler + Leader Election | `@Scheduled` `PromotionService` guarded by `LeaderElector` |
| Worker Pool | `ThreadPoolTaskExecutor` running `WorkerLoop`s |
| Executor | `JobExecutor` interface, one implementation per job type (e.g. `WebhookExecutor` using `WebClient` with timeout) |
| Lua Scripts | `DefaultRedisScript<Long>` via `StringRedisTemplate.execute` |
| Prometheus | Micrometer + `micrometer-registry-prometheus` |

---

## 9. Reading your load test honestly

- 1,200 requests / 4 min, 10 clients, p95 19 ms, p99 22 ms. This proves the **API submit path** is fast (it only does one DB tx).
- That is only ~5 req/s. It does **not** yet prove high throughput, worker scaling, or failure recovery.
- Next tests to run: (a) 10k-100k jobs queued and measure drain rate; (b) kill a worker mid-run and confirm reclaim; (c) restart Redis and confirm reconciliation; (d) kill the leader and measure failover time; (e) measure *promotion lag* (`actual_start - scheduled_at`), which is the key scheduler metric.

---

## 10. Interview-ready 30-second summary

"I built a distributed job scheduler with PostgreSQL as the durable source of truth and Redis as the fast dispatch layer. Jobs are written with a transactional outbox, relayed into a Redis ZSET for time-based scheduling, promoted by a leader-elected scheduler via atomic Lua scripts into a Redis Stream, and consumed by workers through consumer groups. Reliability comes from at-least-once delivery, pending-entry reclaim, generation guards against stale executions, jittered exponential backoff, a DLQ, and reconciliation to heal Redis/DB drift."

---

## 11. Learning order if you are starting from zero

1. Redis basics: ZSET, Hash, Stream, consumer groups (redis.io docs, try in `redis-cli`).
2. Lua in Redis (`EVAL`).
3. At-least-once vs exactly-once, idempotency.
4. Outbox pattern.
5. Leader election and leases (read about fencing tokens).
6. Retry strategies (AWS Architecture Blog: "Exponential Backoff and Jitter").
7. Compare with Quartz, db-scheduler, Temporal to see what they solve.