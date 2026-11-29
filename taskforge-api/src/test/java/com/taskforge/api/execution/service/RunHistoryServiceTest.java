package com.taskforge.api.execution.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.taskforge.api.config.ApiException;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.core.validation.SecretRedactor;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class RunHistoryServiceTest {

    private final JobRepository jobRepository = mock(JobRepository.class);
    private final JobRunRepository jobRunRepository = mock(JobRunRepository.class);
    private final RunHistoryService service =
            new RunHistoryService(
                    jobRepository,
                    jobRunRepository,
                    mock(JobRunAttemptRepository.class),
                    mock(RunLogRepository.class),
                    new SecretRedactor());

    @Test
    void rejectsOutputLargerThanTheDownloadCap() {
        UUID runId = UUID.randomUUID();
        JobRun run = mock(JobRun.class);
        when(run.getResultOutput())
                .thenReturn("x".repeat(RunHistoryService.MAX_OUTPUT_DOWNLOAD_BYTES + 1));
        when(run.getJobId()).thenReturn(UUID.randomUUID());
        when(jobRunRepository.findById(runId)).thenReturn(Optional.of(run));

        ApiException exception =
                assertThrows(ApiException.class, () -> service.getRunOutput(runId));

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exception.getStatus());
        assertEquals("OUTPUT_TOO_LARGE", exception.getCode());
    }

    @Test
    void sanitisesTheJobNameIntoASafeDownloadFilename() {
        UUID runId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        JobRun run = mock(JobRun.class);
        Job job = mock(Job.class);
        when(run.getResultOutput()).thenReturn("job_id\n1\n");
        when(run.getJobId()).thenReturn(jobId);
        when(job.getName()).thenReturn("../Daily Report\r\n: Q1?");
        when(jobRunRepository.findById(runId)).thenReturn(Optional.of(run));
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));

        RunHistoryService.RunOutputDownload download = service.getRunOutput(runId);

        assertEquals("Daily-Report-Q1-" + runId + ".csv", download.filename());
        assertFalse(download.filename().contains(".."));
    }
}
