package com.taskforge.api.execution.controller;

import com.taskforge.api.execution.dto.RunDetailResponse;
import com.taskforge.api.execution.dto.RunLogResponse;
import com.taskforge.api.execution.service.RunHistoryService;
import com.taskforge.api.job.dto.JobRunResponse;
import com.taskforge.api.job.dto.PageResponse;
import com.taskforge.core.model.RunState;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class RunHistoryController {

    private final RunHistoryService runHistoryService;

    public RunHistoryController(RunHistoryService runHistoryService) {
        this.runHistoryService = runHistoryService;
    }

    @GetMapping("/jobs/{jobId}/runs")
    public PageResponse<JobRunResponse> listRuns(
            @PathVariable UUID jobId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) RunState state) {
        return runHistoryService.listRuns(jobId, page, size, state);
    }

    @GetMapping("/runs/{runId}")
    public RunDetailResponse getRun(@PathVariable UUID runId) {
        return runHistoryService.getRun(runId);
    }

    @GetMapping("/runs/{runId}/logs")
    public PageResponse<RunLogResponse> listLogs(
            @PathVariable UUID runId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return runHistoryService.listLogs(runId, page, size);
    }

    @GetMapping("/runs/{runId}/output")
    public ResponseEntity<byte[]> downloadOutput(@PathVariable UUID runId) {
        RunHistoryService.RunOutputDownload download = runHistoryService.getRunOutput(runId);
        ContentDisposition disposition =
                ContentDisposition.attachment().filename(download.filename()).build();
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("text/csv"))
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .contentLength(download.content().length)
                .body(download.content());
    }
}
