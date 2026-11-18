CREATE INDEX idx_job_run_history
    ON job_run (job_id, created_at DESC, id DESC);

CREATE INDEX idx_job_run_history_by_state
    ON job_run (job_id, state, created_at DESC, id DESC);

CREATE INDEX idx_job_run_running_worker
    ON job_run (claimed_by)
    WHERE state = 'RUNNING';

CREATE INDEX idx_run_log_run_id_order
    ON run_log (run_id, id);

CREATE INDEX idx_worker_listing
    ON worker (last_heartbeat_at DESC, worker_id ASC);

DROP INDEX idx_job_run_job_created_at;
