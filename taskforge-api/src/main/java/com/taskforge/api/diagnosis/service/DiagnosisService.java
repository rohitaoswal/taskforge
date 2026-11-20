package com.taskforge.api.diagnosis.service;

import com.taskforge.api.config.ApiException;
import com.taskforge.api.diagnosis.config.AiDiagnosisProperties;
import com.taskforge.api.diagnosis.dto.RunDiagnosisResponse;
import com.taskforge.api.diagnosis.model.DiagnosisModel;
import com.taskforge.api.diagnosis.model.DiagnosisPrompt;
import com.taskforge.core.model.DiagnosisStatus;
import com.taskforge.core.model.RunDiagnosis;
import com.taskforge.core.validation.SecretRedactor;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class DiagnosisService {

    private static final String FAILED_TIMEOUT = "AI diagnosis timed out";
    private static final String FAILED_MODEL = "AI diagnosis model failed";
    private static final String FAILED_OUTPUT = "AI diagnosis returned an invalid response";
    private static final String FAILED_BUSY = "AI diagnosis is busy; try again later";

    private final AiDiagnosisProperties properties;
    private final DiagnosisStore store;
    private final DiagnosisPromptBuilder promptBuilder;
    private final SecretRedactor secretRedactor;
    private final Clock clock;
    private final ObjectProvider<DiagnosisModel> modelProvider;
    private final ObjectProvider<ExecutorService> executorProvider;

    public DiagnosisService(
            AiDiagnosisProperties properties,
            DiagnosisStore store,
            DiagnosisPromptBuilder promptBuilder,
            SecretRedactor secretRedactor,
            Clock clock,
            ObjectProvider<DiagnosisModel> modelProvider,
            ObjectProvider<ExecutorService> executorProvider) {
        this.properties = properties;
        this.store = store;
        this.promptBuilder = promptBuilder;
        this.secretRedactor = secretRedactor;
        this.clock = clock;
        this.modelProvider = modelProvider;
        this.executorProvider = executorProvider;
    }

    public RunDiagnosisResponse get(UUID runId) {
        requireEnabled();
        return RunDiagnosisResponse.from(store.get(runId), secretRedactor);
    }

    public DiagnosisCreateResult create(UUID runId, boolean force) {
        requireEnabled();
        DiagnosisModel model = modelProvider.getIfAvailable();
        ExecutorService executor = executorProvider.getIfAvailable();
        if (model == null || executor == null) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_DIAGNOSIS_UNAVAILABLE",
                    "AI diagnosis is enabled but unavailable");
        }

        Instant startedAt = clock.instant();
        DiagnosisStore.Reservation reservation =
                store.reserve(runId, force, properties.model(), startedAt);
        if (!reservation.callModel()) {
            return new DiagnosisCreateResult(
                    RunDiagnosisResponse.from(reservation.diagnosis(), secretRedactor),
                    reservation.created());
        }

        DiagnosisStore.DiagnosisInput input = store.loadInput(runId);
        DiagnosisPrompt prompt =
                promptBuilder.build(input.run(), input.attempts(), input.logs());
        Future<String> future;
        try {
            future =
                    executor.submit(
                            () -> model.generate(prompt.systemPrompt(), prompt.userPrompt()));
        } catch (RejectedExecutionException exception) {
            markFailed(runId, FAILED_BUSY);
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE, "DIAGNOSIS_BUSY", FAILED_BUSY);
        }

        String raw;
        try {
            raw = future.get(properties.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            future.cancel(true);
            markFailed(runId, FAILED_TIMEOUT);
            throw new ApiException(
                    HttpStatus.GATEWAY_TIMEOUT, "DIAGNOSIS_TIMEOUT", FAILED_TIMEOUT);
        } catch (ExecutionException exception) {
            markFailed(runId, FAILED_MODEL);
            throw new ApiException(HttpStatus.BAD_GATEWAY, "DIAGNOSIS_FAILED", FAILED_MODEL);
        } catch (InterruptedException exception) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            markFailed(runId, FAILED_MODEL);
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE, "DIAGNOSIS_INTERRUPTED", FAILED_MODEL);
        }

        String diagnosisText;
        try {
            diagnosisText = validateOutput(raw);
        } catch (IllegalArgumentException exception) {
            markFailed(runId, FAILED_OUTPUT);
            throw new ApiException(
                    HttpStatus.BAD_GATEWAY, "DIAGNOSIS_INVALID_OUTPUT", FAILED_OUTPUT);
        }

        RunDiagnosis completed =
                store.complete(runId, DiagnosisStatus.SUCCEEDED, diagnosisText, clock.instant());
        return new DiagnosisCreateResult(
                RunDiagnosisResponse.from(completed, secretRedactor), reservation.created());
    }

    private void markFailed(UUID runId, String safeMessage) {
        store.complete(runId, DiagnosisStatus.FAILED, safeMessage, clock.instant());
    }

    private String validateOutput(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("missing output");
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("blank output");
        }
        for (int index = 0; index < normalized.length(); index++) {
            char character = normalized.charAt(index);
            if ((character < 0x20 && character != '\n' && character != '\t')
                    || character == 0x7f) {
                throw new IllegalArgumentException("control character in output");
            }
        }
        if (normalized.codePointCount(0, normalized.length()) > properties.maxOutputChars()) {
            throw new IllegalArgumentException("oversized output");
        }
        String redacted = secretRedactor.redactText(normalized);
        if (redacted.codePointCount(0, redacted.length()) > properties.maxOutputChars()
                || redacted.getBytes(StandardCharsets.UTF_8).length
                        > RunDiagnosis.MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("oversized redacted output");
        }
        return redacted;
    }

    private void requireEnabled() {
        if (!properties.enabled()) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_DIAGNOSIS_DISABLED",
                    "AI diagnosis is not enabled");
        }
    }

    public record DiagnosisCreateResult(RunDiagnosisResponse response, boolean created) {
        public DiagnosisCreateResult {
            Objects.requireNonNull(response, "response must not be null");
        }
    }
}
