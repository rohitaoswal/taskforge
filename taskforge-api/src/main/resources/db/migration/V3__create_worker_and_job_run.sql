CREATE TABLE worker (
    worker_id UUID PRIMARY KEY,
    hostname VARCHAR(255) NOT NULL,
    pid INTEGER NOT NULL,
    version VARCHAR(64) NOT NULL,
    started_at TIMESTAMPTZ NOT NULL,
    last_heartbeat_at TIMESTAMPTZ NOT NULL,
    stopped_at TIMESTAMPTZ
);

CREATE INDEX idx_worker_last_heartbeat_at ON worker (last_heartbeat_at);

CREATE TABLE job_run (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    job_id UUID NOT NULL REFERENCES job(id),
    trigger_kind VARCHAR(20) NOT NULL,
    scheduled_for TIMESTAMPTZ,
    state VARCHAR(20) NOT NULL,
    attempt_count INTEGER NOT NULL,
    max_attempts INTEGER NOT NULL,
    next_attempt_at TIMESTAMPTZ,
    claimed_by UUID REFERENCES worker(worker_id),
    claim_token UUID UNIQUE,
    lease_expires_at TIMESTAMPTZ,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    result_output TEXT,
    result_summary TEXT,
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_job_run_trigger CHECK (
        (trigger_kind = 'SCHEDULED' AND scheduled_for IS NOT NULL)
        OR (trigger_kind = 'MANUAL' AND scheduled_for IS NULL)
    ),
    CONSTRAINT ck_job_run_state CHECK (
        state IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'RETRY_WAIT', 'DEAD')
    ),
    CONSTRAINT ck_job_run_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1),
    CONSTRAINT ck_job_run_claim CHECK (
        (state = 'RUNNING'
            AND claimed_by IS NOT NULL
            AND claim_token IS NOT NULL
            AND lease_expires_at IS NOT NULL)
        OR (state <> 'RUNNING'
            AND claimed_by IS NULL
            AND claim_token IS NULL
            AND lease_expires_at IS NULL)
    ),
    CONSTRAINT ck_job_run_lifecycle CHECK (
        (state IN ('PENDING', 'RETRY_WAIT')
            AND next_attempt_at IS NOT NULL
            AND finished_at IS NULL)
        OR (state = 'RUNNING'
            AND next_attempt_at IS NULL
            AND finished_at IS NULL)
        OR (state IN ('SUCCEEDED', 'DEAD')
            AND next_attempt_at IS NULL
            AND finished_at IS NOT NULL)
    ),
    CONSTRAINT ck_job_run_result_size CHECK (
        result_output IS NULL OR octet_length(result_output) <= 1048576
    )
);

CREATE UNIQUE INDEX uq_job_run_scheduled_occurrence
    ON job_run (job_id, scheduled_for)
    WHERE scheduled_for IS NOT NULL;
CREATE INDEX idx_job_run_claimable
    ON job_run (next_attempt_at, id)
    WHERE state IN ('PENDING', 'RETRY_WAIT');
CREATE INDEX idx_job_run_running_lease
    ON job_run (lease_expires_at)
    WHERE state = 'RUNNING';
CREATE INDEX idx_job_run_job_created_at
    ON job_run (job_id, created_at DESC);
