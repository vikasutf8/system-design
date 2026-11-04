# Issue Log

Append new issues with the next ID. Keep historical rows; do not renumber.

| ID | Issue | Evidence | Root cause | Fix / action | Status |
|----|-------|----------|------------|--------------|--------|
| #1 | Application fails to start while binding `spring.jackson.serialization` | `No enum constant tools.jackson.databind.SerializationFeature.write-dates-as-timestamps` during `JacksonProperties` binding | Spring Boot 4 uses Jackson 3. Date/time features such as `WRITE_DATES_AS_TIMESTAMPS` moved from `SerializationFeature` to `DateTimeFeature`. `spring.jackson.serialization.*` accepts only `SerializationFeature`. | Removed `spring.jackson.serialization.write-dates-as-timestamps: false` from `application.yml`. Jackson 3 writes ISO-8601 dates by default. Rebuild and restart. | Fixed |
| #2 | Netty macOS DNS native provider warning | `Can not find io.netty.resolver.dns.macos.MacOSDnsServerAddressStreamProvider` | The optional `netty-resolver-dns-native-macos` artifact is not on the classpath. Netty falls back to the system DNS resolver. | Non-blocking. Add `io.netty:netty-resolver-dns-native-macos` with the appropriate `osx-aarch_64`/`osx-x86_64` classifier only if macOS DNS behavior needs it. | Known warning |
| #3 | Hibernate reports no JTA platform | `HHH000489: No JTA platform available` | The application uses local Spring-managed JDBC/JPA transactions, not JTA/XA. | No action required for this deployment. Configure a JTA platform only if XA transactions are introduced. | Informational |
| #4 | `/docs` and `/favicon.ico` returned 500 with `NoResourceFoundException` stack traces | `No static resource docs for request '/docs'` logged as `event=api.error status=500` | Swagger UI was configured at `/swagger-ui.html`, not `/docs`; the generic `Exception` handler also mapped missing static resources to 500. | Set `springdoc.swagger-ui.path=/docs` and added a `NoResourceFoundException` handler returning 404 without a stack trace. Use `/docs` after restart. | Fixed |
| #5 | Worker logs `QueryTimeoutException` during normal blocking stream reads | `WorkerLoop - event=worker.read.failed errorClass=QueryTimeoutException` | `spring.data.redis.timeout` was 2s, equal to `WORKER_BLOCK_MS=2000`; Lettuce timed out the blocking `XREAD` before Redis returned. | Increased default `REDIS_TIMEOUT` to 5s and documented `REDIS_TIMEOUT > WORKER_BLOCK_MS`; added both to Compose. | Fixed |
| #6 | Job submission fails with `InvalidDataAccessApiUsageException` when writing JSONB payload | `Could not deserialize string to java type: class tools.jackson.databind.JsonNode` | Hibernate 7.4 chooses its Jackson 2 `FormatMapper` when both Jackson 2 and Jackson 3 are on the classpath; Jackson 2 cannot deserialize the Jackson 3 `JsonNode` used by the entity. | Set `spring.jpa.properties.hibernate.type.json_format_mapper=jackson3` so Hibernate uses `Jackson3JsonFormatMapper`. Restart and resubmit. | Fixed |
| #7 | Redis job hash stays `SCHEDULED` after the job succeeds | Redis hash `status=SCHEDULED` while `GET /api/v1/jobs/{id}` and PostgreSQL show `SUCCEEDED` | The worker updated PostgreSQL on success/dead but only the retry Lua script refreshed the Redis hash. | Added best-effort hash updates for `RUNNING`, `SUCCEEDED`, and `DEAD`; PostgreSQL remains authoritative if Redis is unavailable. Restart to apply. | Fixed |

## Issue template

```markdown
| #N | Short title | Exact error/log line | Why it happened | What changed / next step | Fixed / Open / Known warning |
```
➜  distributed_schudular_job git:(main) ✗ docker compose exec postgres psql -U scheduler -d scheduler                                                                          
psql (17.11)
Type "help" for help.

scheduler=# \dt
List of relations
Schema |         Name          | Type  |   Owner   
--------+-----------------------+-------+-----------
public | cron_definitions      | table | scheduler
public | flyway_schema_history | table | scheduler
public | job_executions        | table | scheduler
public | jobs                  | table | scheduler
public | outbox                | table | scheduler
(5 rows)

scheduler=# \d jobs
Table "public.jobs"
Column      |           Type           | Collation | Nullable | Default
-----------------+--------------------------+-----------+----------+---------
id              | uuid                     |           | not null |
client_id       | character varying(64)    |           | not null |
type            | character varying(64)    |           | not null |
payload         | jsonb                    |           | not null |
status          | character varying(16)    |           | not null |
scheduled_at    | timestamp with time zone |           | not null |
attempts        | integer                  |           | not null | 0
max_attempts    | integer                  |           | not null | 5
generation      | bigint                   |           | not null | 1
last_error      | text                     |           |          |
cron_id         | uuid                     |           |          |
fire_time       | timestamp with time zone |           |          |
idempotency_key | character varying(128)   |           |          |
locked_until    | timestamp with time zone |           |          |
created_at      | timestamp with time zone |           | not null |
updated_at      | timestamp with time zone |           | not null |
Indexes:
"jobs_pkey" PRIMARY KEY, btree (id)
"ix_jobs_cron" btree (cron_id, fire_time) WHERE cron_id IS NOT NULL
"ix_jobs_due" btree (status, scheduled_at) WHERE status::text = ANY (ARRAY['SCHEDULED'::character varying, 'RETRYING'::character varying]::text[])
"ix_jobs_running_lease" btree (locked_until) WHERE status::text = 'RUNNING'::text
"ux_jobs_client_idempotency" UNIQUE, btree (client_id, idempotency_key) WHERE idempotency_key IS NOT NULL
Check constraints:
"jobs_status_check" CHECK (status::text = ANY (ARRAY['SCHEDULED'::character varying, 'RUNNING'::character varying, 'RETRYING'::character varying, 'SUCCEEDED'::character varying, 'DEAD'::character varying, 'CANCELLED'::character varying]::text[]))
Referenced by:
TABLE "job_executions" CONSTRAINT "job_executions_job_id_fkey" FOREIGN KEY (job_id) REFERENCES jobs(id) ON DELETE CASCADE
TABLE "outbox" CONSTRAINT "outbox_job_id_fkey" FOREIGN KEY (job_id) REFERENCES jobs(id) ON DELETE CASCADE

scheduler=# SELECT id, type, status, attempts, max_attempts, generation, payload, last_error
scheduler-# FROM jobs
scheduler-# ORDER BY created_at DESC
scheduler-# LIMIT 10;
id                  | type |  status   | attempts | max_attempts | generation |                     payload                      | last_error
--------------------------------------+------+-----------+----------+--------------+------------+--------------------------------------------------+------------
10dcb8cf-e2a2-4022-95ab-39b1eb2f799d | NOOP | SCHEDULED |        0 |            3 |          1 | {"prompt": "Summarize the deployment checklist"} |
(1 row)

scheduler=#
scheduler=# SELECT id, job_id, generation, attempt, result, error_class, error
scheduler-# FROM job_executions
scheduler-# ORDER BY started_at DESC
scheduler-# LIMIT 10;
id | job_id | generation | attempt | result | error_class | error
----+--------+------------+---------+--------+-------------+-------
(0 rows)

scheduler=# SELECT id, job_id, status, attempts
scheduler-# FROM outbox
scheduler-# ORDER BY created_at DESC
scheduler-# LIMIT 10;
id |                job_id                | status | attempts
----+--------------------------------------+--------+----------
1 | 10dcb8cf-e2a2-4022-95ab-39b1eb2f799d | SENT   |        0
(1 row)

scheduler=# SELECT id, job_id, status, attempts
FROM outbox
ORDER BY created_at DESC
LIMIT 10;
id |                job_id                | status | attempts
----+--------------------------------------+--------+----------
1 | 10dcb8cf-e2a2-4022-95ab-39b1eb2f799d | SENT   |        0
(1 row)

scheduler=# SELECT id, job_id, status, attempts
FROM outbox
ORDER BY created_at DESC
LIMIT 10;
id |                job_id                | status | attempts
----+--------------------------------------+--------+----------
1 | 10dcb8cf-e2a2-4022-95ab-39b1eb2f799d | SENT   |        0
(1 row)

scheduler=# SELECT id, type, status, attempts, generation, last_error, updated_at
scheduler-# FROM jobs
scheduler-# WHERE id = '10dcb8cf-e2a2-4022-95ab-39b1eb2f799d';
id                  | type |  status   | attempts | generation | last_error |          updated_at           
--------------------------------------+------+-----------+----------+------------+------------+-------------------------------
10dcb8cf-e2a2-4022-95ab-39b1eb2f799d | NOOP | SUCCEEDED |        1 |          1 |            | 2026-11-04 10:00:00.819255+00
(1 row)

scheduler=# SELECT generation, attempt, result, error_class, started_at, finished_at
scheduler-# FROM job_executions
scheduler-# WHERE job_id = '10dcb8cf-e2a2-4022-95ab-39b1eb2f799d'
scheduler-# ORDER BY started_at DESC;
generation | attempt |  result   | error_class |          started_at           |          finished_at          
------------+---------+-----------+-------------+-------------------------------+-------------------------------
1 |       1 | SUCCEEDED |             | 2026-11-04 10:00:00.750598+00 | 2026-11-04 10:00:00.821729+00
(1 row)

