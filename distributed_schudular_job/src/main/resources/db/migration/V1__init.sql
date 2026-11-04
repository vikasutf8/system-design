CREATE TABLE jobs (
    id UUID PRIMARY KEY,
    client_id VARCHAR(64) NOT NULL,
    type VARCHAR(64) NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(16) NOT NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 5,
    generation BIGINT NOT NULL DEFAULT 1,
    last_error TEXT,
    cron_id UUID,
    fire_time TIMESTAMPTZ,
    idempotency_key VARCHAR(128),
    locked_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT jobs_status_check
        CHECK (status IN ('SCHEDULED', 'RUNNING', 'RETRYING', 'SUCCEEDED', 'DEAD', 'CANCELLED'))
);

CREATE UNIQUE INDEX ux_jobs_client_idempotency
    ON jobs (client_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX ix_jobs_due
    ON jobs (status, scheduled_at)
    WHERE status IN ('SCHEDULED', 'RETRYING');

CREATE INDEX ix_jobs_running_lease
    ON jobs (locked_until)
    WHERE status = 'RUNNING';

CREATE INDEX ix_jobs_cron
    ON jobs (cron_id, fire_time)
    WHERE cron_id IS NOT NULL;

CREATE TABLE job_executions (
    id BIGSERIAL PRIMARY KEY,
    job_id UUID NOT NULL REFERENCES jobs (id) ON DELETE CASCADE,
    generation BIGINT NOT NULL,
    attempt INTEGER NOT NULL,
    worker_id VARCHAR(128),
    started_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    result VARCHAR(16),
    error_class VARCHAR(128),
    error TEXT
);

CREATE INDEX ix_job_executions_job_started
    ON job_executions (job_id, started_at DESC);

CREATE TABLE outbox (
    id BIGSERIAL PRIMARY KEY,
    job_id UUID NOT NULL REFERENCES jobs (id) ON DELETE CASCADE,
    generation BIGINT NOT NULL,
    status VARCHAR(8) NOT NULL DEFAULT 'PENDING',
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT outbox_status_check CHECK (status IN ('PENDING', 'SENT'))
);

CREATE INDEX ix_outbox_pending
    ON outbox (status, id)
    WHERE status = 'PENDING';

CREATE TABLE cron_definitions (
    id UUID PRIMARY KEY,
    name VARCHAR(128) NOT NULL UNIQUE,
    cron_expr VARCHAR(128) NOT NULL,
    timezone VARCHAR(64) NOT NULL,
    job_type VARCHAR(64) NOT NULL,
    payload JSONB NOT NULL,
    max_attempts INTEGER NOT NULL DEFAULT 5,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    next_fire_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_cron_due
    ON cron_definitions (next_fire_at)
    WHERE enabled;
