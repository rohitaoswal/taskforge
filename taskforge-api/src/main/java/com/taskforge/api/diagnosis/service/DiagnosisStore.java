package com.taskforge.api.diagnosis.service;

import com.taskforge.api.config.ApiException;
import com.taskforge.api.diagnosis.config.AiDiagnosisProperties;
import com.taskforge.core.model.DiagnosisStatus;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobRunAttempt;
import com.taskforge.core.model.RunDiagnosis;
import com.taskforge.core.model.RunLog;
import com.taskforge.core.model.RunState;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.RunDiagnosisRepository;
import com.taskforge.core.repository.RunLogRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DiagnosisStore {

    private final JobRunRepository jobRunRepository;
    private final JobRunAttemptRepository attemptRepository;
    private final RunLogRepository runLogRepository;
    private final RunDiagnosisRepository diagnosisRepository;
    private final AiDiagnosisProperties properties;

    public DiagnosisStore(
            JobRunRepository jobRunRepository,
            JobRunAttemptRepository attemptRepository,
            RunLogRepository runLogRepository,
            RunDiagnosisRepository diagnosisRepository,
            AiDiagnosisProperties properties) {
        this.jobRunRepository = jobRunRepository;
        this.attemptRepository = attemptRepository;
        this.runLogRepository = runLogRepository;
        this.diagnosisRepository = diagnosisRepository;
        this.properties = properties;
    }

    @Transactional
    public Reservation reserve(UUID runId, boolean force, String modelName, Instant now) {
        JobRun run = requireRun(runId);
        if (run.getState() != RunState.DEAD) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "RUN_NOT_ELIGIBLE",
                    "Only DEAD runs can be diagnosed");
        }

        RunDiagnosis existing = diagnosisRepository.findByRunIdForUpdate(runId).orElse(null);
        if (existing == null) {
            RunDiagnosis diagnosis =
                    diagnosisRepository.saveAndFlush(
                            RunDiagnosis.running(runId, modelName, now));
            return new Reservation(diagnosis, true, true);
        }
        if (!force) {
            return new Reservation(existing, false, false);
        }
        if (existing.getStatus() == DiagnosisStatus.RUNNING) {
            Instant staleAfter = existing.getUpdatedAt().plus(properties.timeout()).plus(properties.cooldown());
            if (now.isBefore(staleAfter)) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "DIAGNOSIS_IN_PROGRESS",
                        "A diagnosis is already in progress for this run");
            }
        } else if (now.isBefore(existing.getUpdatedAt().plus(properties.cooldown()))) {
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "DIAGNOSIS_COOLDOWN",
                    "Diagnosis regeneration is cooling down");
        }
        existing.restart(modelName, now);
        diagnosisRepository.saveAndFlush(existing);
        return new Reservation(existing, true, false);
    }

    @Transactional(readOnly = true)
    public DiagnosisInput loadInput(UUID runId) {
        JobRun run = requireRun(runId);
        List<JobRunAttempt> attempts = attemptRepository.findByRunIdOrderByAttemptNoAsc(runId);
        List<RunLog> newestFirst =
                runLogRepository.findByRunIdOrderByIdDesc(
                        runId, PageRequest.of(0, properties.maxLogLines()));
        List<RunLog> chronological = new ArrayList<>(newestFirst);
        java.util.Collections.reverse(chronological);
        return new DiagnosisInput(run, attempts, List.copyOf(chronological));
    }

    @Transactional
    public RunDiagnosis complete(
            UUID runId, DiagnosisStatus status, String text, Instant now) {
        RunDiagnosis diagnosis =
                diagnosisRepository
                        .findByRunId(runId)
                        .orElseThrow(
                                () ->
                                        new ApiException(
                                                HttpStatus.NOT_FOUND,
                                                "DIAGNOSIS_NOT_FOUND",
                                                "Diagnosis not found"));
        if (diagnosis.getStatus() == DiagnosisStatus.RUNNING) {
            diagnosis.complete(status, text, now);
            diagnosisRepository.saveAndFlush(diagnosis);
        }
        return diagnosis;
    }

    @Transactional(readOnly = true)
    public RunDiagnosis get(UUID runId) {
        requireRun(runId);
        return diagnosisRepository
                .findByRunId(runId)
                .orElseThrow(
                        () ->
                                new ApiException(
                                        HttpStatus.NOT_FOUND,
                                        "DIAGNOSIS_NOT_FOUND",
                                        "Diagnosis not found"));
    }

    private JobRun requireRun(UUID runId) {
        return jobRunRepository
                .findById(runId)
                .orElseThrow(
                        () ->
                                new ApiException(
                                        HttpStatus.NOT_FOUND,
                                        "RUN_NOT_FOUND",
                                        "Run not found"));
    }

    public record Reservation(RunDiagnosis diagnosis, boolean callModel, boolean created) {
    }

    public record DiagnosisInput(JobRun run, List<JobRunAttempt> attempts, List<RunLog> logs) {
    }
}
