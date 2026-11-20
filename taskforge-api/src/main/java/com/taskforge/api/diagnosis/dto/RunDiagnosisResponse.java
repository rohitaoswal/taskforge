package com.taskforge.api.diagnosis.dto;

import com.taskforge.core.model.DiagnosisStatus;
import com.taskforge.core.model.RunDiagnosis;
import com.taskforge.core.validation.SecretRedactor;
import java.time.Instant;
import java.util.UUID;

public record RunDiagnosisResponse(
        UUID id,
        UUID runId,
        DiagnosisStatus status,
        String diagnosisText,
        String modelName,
        Instant createdAt,
        Instant updatedAt) {

    public static RunDiagnosisResponse from(RunDiagnosis diagnosis, SecretRedactor redactor) {
        return new RunDiagnosisResponse(
                diagnosis.getId(),
                diagnosis.getRunId(),
                diagnosis.getStatus(),
                redactor.redactText(diagnosis.getDiagnosisText()),
                diagnosis.getModelName(),
                diagnosis.getCreatedAt(),
                diagnosis.getUpdatedAt());
    }
}
