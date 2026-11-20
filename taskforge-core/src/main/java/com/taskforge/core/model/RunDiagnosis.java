package com.taskforge.core.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "run_diagnosis")
public class RunDiagnosis {

    public static final int MAX_TEXT_BYTES = 16_384;

    @Id
    private UUID id;

    @Column(name = "run_id", nullable = false, updatable = false, unique = true)
    private UUID runId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private DiagnosisStatus status;

    @Column(name = "diagnosis_text", nullable = false, columnDefinition = "text")
    private String diagnosisText;

    @Column(name = "model_name", nullable = false, length = 255)
    private String modelName;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected RunDiagnosis() {
    }

    public static RunDiagnosis running(UUID runId, String modelName, Instant now) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(modelName, "modelName must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (modelName.isBlank() || modelName.length() > 255) {
            throw new IllegalArgumentException("modelName must be 1..255 characters");
        }

        RunDiagnosis diagnosis = new RunDiagnosis();
        diagnosis.id = UUID.randomUUID();
        diagnosis.runId = runId;
        diagnosis.status = DiagnosisStatus.RUNNING;
        diagnosis.diagnosisText = "";
        diagnosis.modelName = modelName;
        diagnosis.createdAt = now;
        diagnosis.updatedAt = now;
        return diagnosis;
    }

    public void restart(String modelName, Instant now) {
        validateModelName(modelName);
        Objects.requireNonNull(now, "now must not be null");
        this.status = DiagnosisStatus.RUNNING;
        this.diagnosisText = "";
        this.modelName = modelName;
        this.updatedAt = now;
    }

    public void complete(DiagnosisStatus status, String text, Instant now) {
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(text, "text must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (status == DiagnosisStatus.RUNNING) {
            throw new IllegalArgumentException("completion status must be SUCCEEDED or FAILED");
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("diagnosis text exceeds 16 KiB UTF-8");
        }
        this.status = status;
        this.diagnosisText = text;
        this.updatedAt = now;
    }

    private static void validateModelName(String modelName) {
        Objects.requireNonNull(modelName, "modelName must not be null");
        if (modelName.isBlank() || modelName.length() > 255) {
            throw new IllegalArgumentException("modelName must be 1..255 characters");
        }
    }

    public UUID getId() {
        return id;
    }

    public UUID getRunId() {
        return runId;
    }

    public DiagnosisStatus getStatus() {
        return status;
    }

    public String getDiagnosisText() {
        return diagnosisText;
    }

    public String getModelName() {
        return modelName;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
