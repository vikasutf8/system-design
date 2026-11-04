# Task Tracker: Distributed Job Scheduler

Legend: `[x]` done, `[ ]` pending or requires a live-service/manual check.

Status note: the application was intentionally not started by the implementation agent. The remaining unchecked runtime items are covered by `guide.md` for manual execution.

## 1. Documentation and Design

- [x] Read the source architecture and scheduler requirements.
- [x] Create `mongodb-backed-nodejs-job-scheduler.md` from the supplied design content.
- [x] Create `plan.md` with phased implementation and risks.
- [x] Create `hld.md` with architecture, flows, scaling, and observability.
- [x] Create `lld.md` with schema, Redis keys, algorithms, and failure handling.
- [x] Update `lld.md` stack to Java 25 / Spring Boot 4.1.2 / Maven 3.9+ / Jackson 3.
- [x] Update `lld.md` project structure to an industry-standard feature-first package layout.
- [x] Document the logging standard and MDC fields in `lld.md`.
- [x] Document optional AI executor integration in `lld.md`.
- [x] Document Docker Compose, Prometheus, alerts, and Grafana topology in `lld.md`.
- [x] Create `guide.md` with setup, run, API, observability, and troubleshooting commands.
- [x] Reconcile final implementation details with `lld.md` and repository layout.

## 2. Project Scaffold and Build

- [x] Create Maven `pom.xml`.
- [x] Configure Java 25 release and UTF-8 encoding.
- [x] Add Spring Boot web, JPA, JDBC, Redis, validation, actuator, aspect, and Flyway starters.
- [x] Add PostgreSQL, Flyway PostgreSQL, Micrometer Prometheus, and springdoc OpenAPI dependencies.
- [x] Add Maven Enforcer rules for Java 25 and Maven 3.9+.
- [x] Create `SchedulerApplication` entry point.
- [x] Create `AsyncConfig` with a bounded worker executor.
- [x] Create `SchedulingConfig`.
- [x] Create `ObservabilityTaskDecorator`.
- [x] Migrate JSON code to Jackson 3 (`tools.jackson`) provided by Spring Boot 4.
- [x] Generate the Maven Wrapper (`mvnw`, `mvnw.cmd`, `.mvn/`).
- [x] Make `./mvnw -q -DskipTests package` pass.
- [x] Make `./mvnw test` pass.
- [ ] Add checkstyle/Spotless or equivalent static checks if desired.

## 3. Configuration and Migrations

- [x] Create typed `SchedulerProperties` for all scheduler settings.
- [x] Create `application.yml` with all nested scheduler properties.
- [x] Add environment-variable overrides for database, Redis, worker, retry, AI, and security.
- [x] Create `application-local.yml` for local webhook testing.
- [x] Create `V1__init.sql` for `jobs`, `job_executions`, `outbox`, and `cron_definitions`.
- [x] Add job idempotency, due-job, running-lease, outbox, and cron indexes.
- [x] Document connection-pool and Redis timeout tuning in `guide.md`.
- [ ] Validate Flyway migration against a real PostgreSQL instance.
- [ ] Validate Hibernate `ddl-auto=validate` with PostgreSQL `jsonb` columns.

## 4. Domain and Persistence

- [x] Create `Job` entity and `JobStatus` enum.
- [x] Create `JobExecution` entity.
- [x] Create `OutboxEntry` entity.
- [x] Create `CronDefinition` entity.
- [x] Create `JobRepository`.
- [x] Create `JobExecutionRepository` with execution history lookup.
- [x] Create `OutboxRepository`.
- [x] Create `CronDefinitionRepository`.
- [x] Create `JobStateDao` for atomic claim, success, retry, dead, cancel, and reschedule transitions.
- [x] Create `OutboxDao` with `FOR UPDATE SKIP LOCKED`.
- [x] Add row records `ClaimedJob`, `RunningJob`, `ScheduledJob`, and `OutboxRow`.
- [ ] Add repository/DAO integration tests with PostgreSQL.
- [ ] Review indexes with `EXPLAIN ANALYZE` on realistic data volumes.

## 5. Submission and Job API

- [x] Create `JobRequest`, `RescheduleRequest`, `JobResponse`, and `JobExecutionResponse`.
- [x] Create `JobTypeCatalog` abstraction.
- [x] Implement payload size and type validation.
- [x] Implement idempotency-key lookup and conflict handling.
- [x] Implement transactional job + outbox write in `JobWriteService`.
- [x] Implement `JobSubmissionService`.
- [x] Implement `JobQueryService`.
- [x] Implement `JobLifecycleService` cancel and reschedule.
- [x] Implement `JobController` submit/get/executions/cancel/reschedule endpoints.
- [x] Implement RFC 7807-style `ApiExceptionHandler`.
- [x] Add springdoc OpenAPI configuration and Swagger UI.
- [x] Annotate job, DLQ, and mock webhook endpoints with OpenAPI metadata.
- [x] Create `swagger.md` with Swagger UI and OpenAPI JSON URLs.
- [x] Document the OpenAI `AI_PROMPT` request in `swagger.md`.
- [ ] Verify Swagger UI at `/docs` and OpenAPI JSON at `/v3/api-docs` after restart.
- [ ] Add endpoint-level integration tests.
- [ ] Verify request validation and idempotency behavior under concurrent submissions.

## 6. Outbox and Redis Dispatch

- [x] Create shard-safe `RedisKeys`.
- [x] Create `JobHashStore` for Redis job metadata.
- [x] Create Lua scripts for promotion, leader renewal, release, reschedule, and DLQ publish.
- [x] Create `LuaScripts` and `LuaScriptConfig`.
- [x] Create `DispatchService` for scheduling, ack, retry reschedule, DLQ, and requeue.
- [x] Create `OutboxRelayService` with scheduled relay and transactional outbox completion.
- [x] Create `LeaderElectionService` with TTL lease, token fencing, renewal, and release.
- [x] Create `PromotionService` with leader fencing and metrics.
- [ ] Verify Lua scripts and stream commands against a real Redis instance.
- [ ] Add outbox relay integration tests.
- [ ] Verify leader failover behavior under Redis interruption and token loss.

## 7. Worker Execution

- [x] Create `JobExecutionContext`.
- [x] Create `RetryPolicy` with exponential backoff, cap, and jitter.
- [x] Create `JobExecutor` abstraction.
- [x] Create `ExecutorRegistry` with duplicate-type protection.
- [x] Create `NoopJobExecutor`.
- [x] Create `WebhookJobExecutor` with timeout, idempotency header, and retryable status handling.
- [x] Create `UrlGuard` for SSRF protection.
- [x] Create optional `AiPromptJobExecutor` for OpenAI-compatible APIs.
- [x] Create `WorkerService` for claim, execute, success, retry, and dead transitions.
- [x] Create `WorkerLoop` using Redis Streams consumer group.
- [x] Add MDC context and per-step execution logging.
- [x] Fix `XGROUP CREATE` to use the Spring Data Redis 4 stream API.
- [x] Add unit tests for `RetryPolicy`, `UrlGuard`, and `ExecutorRegistry`.
- [x] Add unit tests for `WorkerService` state transitions.
- [ ] Test webhook timeout, 4xx, 5xx, and idempotency behavior against live services.
- [ ] Test AI executor with a mock OpenAI-compatible endpoint.

## 8. Recovery, Cron, and DLQ

- [x] Create `PendingReclaimer` for expired database leases.
- [x] Create `PendingReclaimer` pending-stream reclaim logic.
- [x] Create `Reconciler` for Redis drift from PostgreSQL.
- [x] Create `CronService` for due-definition scanning.
- [x] Create `CronFireService` for atomic cron advancement and job creation.
- [x] Create `DlqService` for list and replay.
- [x] Create `DlqController`.
- [x] Confirm Spring Data Redis `PendingMessages` / `claim` API compiles against Redis 4.1.2.
- [x] Document SQL-based cron definition management and a sample definition in `guide.md`.
- [ ] Add recovery and reconciliation integration tests.
- [ ] Verify DLQ replay removes the DLQ record and reschedules the job.

## 9. Observability and Security

- [x] Create `SchedulerMetrics` for submissions, promotions, executions, retries, dead jobs, stale updates, Redis errors, and DLQ replay.
- [x] Create `QueueMetrics` for scheduled, ready, DLQ, and outbox depth.
- [x] Create `JobLogContext` for MDC fields.
- [x] Create `LoggingAspect` for service/controller entry and exit.
- [x] Configure actuator health, metrics, and Prometheus exposure.
- [x] Create optional `ApiKeyFilter` with constant-time comparison.
- [x] Create `MockWebhookController` behind a local-only property.
- [x] Add Prometheus scrape configuration.
- [x] Add Prometheus alert rules for leader, DLQ, outbox, failure rate, and reclaims.
- [x] Add Grafana datasource provisioning.
- [x] Add Grafana dashboard JSON.
- [ ] Verify actual Micrometer metric names and tags against a running application.
- [x] Document production authentication as OAuth2/mTLS in operations runbooks.

## 10. Docker and Local Stack

- [x] Create multi-stage `Dockerfile` for Java 25.
- [x] Create `docker-compose.yml` with PostgreSQL, Redis, RedisInsight, application, Prometheus, and Grafana.
- [x] Add PostgreSQL healthcheck.
- [x] Add Redis healthcheck.
- [x] Add application healthcheck.
- [x] Add persistent volumes for PostgreSQL, Redis, Prometheus, and Grafana.
- [x] Create `.env.example`.
- [x] Add `prometheus/prometheus.yml`.
- [x] Add `prometheus/alerts.yml`.
- [x] Add Grafana datasource and dashboard provisioning files.
- [x] Add RedisInsight GUI at `http://localhost:5540`.
- [x] Validate `docker compose config`.
- [ ] Verify Docker image builds successfully.
- [ ] Verify full stack starts and the application becomes healthy.

## 11. Manual Verification

The application was not started by the implementation agent. These checks are documented in `guide.md`.

- [ ] Start PostgreSQL and Redis.
- [ ] Start the application with the `local` profile.
- [ ] Submit a due `NOOP` job and verify `SUCCEEDED`.
- [ ] Submit a future job and verify outbox relay and ZSET promotion.
- [ ] Submit a `WEBHOOK` job to the local mock endpoint and verify success.
- [ ] Force webhook failures and verify retry backoff.
- [ ] Exhaust retries and verify DLQ entry.
- [ ] Replay a DLQ record and verify rescheduling.
- [ ] Test cancel while scheduled.
- [ ] Test reschedule and attempt reset.
- [ ] Test idempotency replay with the same key.
- [ ] Test worker crash or lease expiry recovery.
- [ ] Test leader failover with two application instances.
- [ ] Test PostgreSQL restart and outbox recovery.
- [ ] Test Redis restart and reconciliation.
- [ ] Run a basic load test and capture p50/p95/p99 latency.

## 12. Finalization

- [x] Create `guide.md`.
- [x] Add an ASCII architecture/flow section to `guide.md`.
- [x] Review documentation against the final code and file layout.
- [x] Validate dashboard JSON and Compose/YAML configuration.
- [x] Add `.gitignore` for build output, IDE files, `.env`, and logs.
- [x] Review `git status` and `git diff` before committing.
- [ ] Commit only when explicitly requested.

## Resolved Build Blockers

- [x] Jackson classes now resolve through Spring Boot 4's Jackson 3 starter.
- [x] `LuaScriptConfig` imports `java.util.List`.
- [x] `WorkerLoop` uses `connection.streamCommands().xGroupCreate(...)`.
- [x] `./mvnw -q -DskipTests package` passes.
- [x] `./mvnw test` passes.
