CREATE TABLE job (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name VARCHAR(120) NOT NULL,
    job_type VARCHAR(20) NOT NULL,
    params JSONB NOT NULL,
    schedule_kind VARCHAR(20) NOT NULL,
    cron_expression VARCHAR(120),
    one_time_at TIMESTAMPTZ,
    time_zone VARCHAR(64) NOT NULL,
    enabled BOOLEAN NOT NULL,
    max_attempts INTEGER NOT NULL,
    retry_backoff_seconds INTEGER NOT NULL,
    timeout_seconds INTEGER NOT NULL,
    next_run_at TIMESTAMPTZ,
    created_by UUID NOT NULL REFERENCES app_user(id),
    updated_by UUID NOT NULL REFERENCES app_user(id),
    version BIGINT NOT NULL DEFAULT 0,
    deleted_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_job_type CHECK (job_type IN ('HTTP', 'EMAIL', 'REPORT')),
    CONSTRAINT ck_job_schedule_kind CHECK (
        (schedule_kind = 'MANUAL' AND cron_expression IS NULL AND one_time_at IS NULL AND next_run_at IS NULL)
        OR (schedule_kind = 'ONCE' AND cron_expression IS NULL AND one_time_at IS NOT NULL)
        OR (schedule_kind = 'CRON' AND cron_expression IS NOT NULL AND one_time_at IS NULL)
    ),
    CONSTRAINT ck_job_limits CHECK (
        max_attempts >= 1
        AND retry_backoff_seconds >= 0
        AND timeout_seconds > 0
    )
);

CREATE UNIQUE INDEX uq_job_active_name ON job (LOWER(name)) WHERE deleted_at IS NULL;
CREATE INDEX idx_job_due ON job (next_run_at)
    WHERE enabled AND deleted_at IS NULL AND next_run_at IS NOT NULL;
CREATE INDEX idx_job_active_created_at ON job (created_at DESC, id DESC)
    WHERE deleted_at IS NULL;
