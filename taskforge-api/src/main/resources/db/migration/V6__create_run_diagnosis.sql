CREATE TABLE run_diagnosis (
    id UUID PRIMARY KEY,
    run_id UUID NOT NULL UNIQUE REFERENCES job_run(id) ON DELETE CASCADE,
    status VARCHAR(20) NOT NULL,
    diagnosis_text TEXT NOT NULL,
    model_name VARCHAR(255) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_run_diagnosis_status CHECK (
        status IN ('RUNNING', 'SUCCEEDED', 'FAILED')
    ),
    CONSTRAINT ck_run_diagnosis_text_size CHECK (
        octet_length(diagnosis_text) <= 16384
    ),
    CONSTRAINT ck_run_diagnosis_model_name CHECK (
        length(trim(model_name)) BETWEEN 1 AND 255
    )
);
