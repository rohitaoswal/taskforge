package com.taskforge.api.job.controller;

import com.taskforge.api.config.AuthenticatedUser;
import com.taskforge.api.job.dto.CreateJobRequest;
import com.taskforge.api.job.dto.JobResponse;
import com.taskforge.api.job.dto.JobRunResponse;
import com.taskforge.api.job.dto.PageResponse;
import com.taskforge.api.job.dto.SchedulePreviewResponse;
import com.taskforge.api.job.dto.UpdateJobRequest;
import com.taskforge.api.job.service.JobService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/jobs")
public class JobController {

    private final JobService jobService;

    public JobController(JobService jobService) {
        this.jobService = jobService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public JobResponse create(
            @Valid @RequestBody CreateJobRequest request,
            @AuthenticationPrincipal AuthenticatedUser currentUser) {
        return jobService.create(request, currentUser);
    }

    @GetMapping
    public PageResponse<JobResponse> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return jobService.list(page, size);
    }

    @GetMapping("/{id}")
    public JobResponse get(@PathVariable UUID id) {
        return jobService.get(id);
    }

    @PutMapping("/{id}")
    public JobResponse update(
            @PathVariable UUID id,
            @Valid @RequestBody UpdateJobRequest request,
            @AuthenticationPrincipal AuthenticatedUser currentUser) {
        return jobService.update(id, request, currentUser);
    }

    @PostMapping("/{id}/enable")
    public JobResponse enable(
            @PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUser currentUser) {
        return jobService.enable(id, currentUser);
    }

    @PostMapping("/{id}/disable")
    public JobResponse disable(
            @PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUser currentUser) {
        return jobService.disable(id, currentUser);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void softDelete(
            @PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUser currentUser) {
        jobService.softDelete(id, currentUser);
    }

    @PostMapping("/{id}/trigger")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public JobRunResponse trigger(@PathVariable UUID id) {
        return jobService.trigger(id);
    }

    @GetMapping("/{id}/schedule-preview")
    public SchedulePreviewResponse preview(
            @PathVariable UUID id, @RequestParam(defaultValue = "5") int count) {
        return jobService.preview(id, count);
    }
}
