package com.taskforge.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RunDiagnosisTest {

    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");

    @Test
    void startsRunningAndCompletesWithBoundedText() {
        UUID runId = UUID.randomUUID();
        RunDiagnosis diagnosis = RunDiagnosis.running(runId, "gemma2:2b", NOW);

        assertEquals(DiagnosisStatus.RUNNING, diagnosis.getStatus());
        assertEquals("", diagnosis.getDiagnosisText());

        diagnosis.complete(DiagnosisStatus.SUCCEEDED, "Likely cause: test", NOW.plusSeconds(2));

        assertEquals(DiagnosisStatus.SUCCEEDED, diagnosis.getStatus());
        assertEquals("Likely cause: test", diagnosis.getDiagnosisText());
        assertEquals(NOW.plusSeconds(2), diagnosis.getUpdatedAt());
    }

    @Test
    void rejectsOversizedDiagnosisText() {
        RunDiagnosis diagnosis = RunDiagnosis.running(UUID.randomUUID(), "model", NOW);
        String oversized = "x".repeat(RunDiagnosis.MAX_TEXT_BYTES + 1);

        assertThrows(
                IllegalArgumentException.class,
                () -> diagnosis.complete(DiagnosisStatus.SUCCEEDED, oversized, NOW));
    }

    @Test
    void rejectsBlankModelName() {
        assertThrows(
                IllegalArgumentException.class,
                () -> RunDiagnosis.running(UUID.randomUUID(), " ", NOW));
    }
}
