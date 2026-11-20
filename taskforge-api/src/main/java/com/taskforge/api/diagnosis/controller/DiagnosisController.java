package com.taskforge.api.diagnosis.controller;

import com.taskforge.api.diagnosis.dto.RunDiagnosisResponse;
import com.taskforge.api.diagnosis.service.DiagnosisService;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/runs/{runId}/diagnosis")
public class DiagnosisController {

    private final DiagnosisService diagnosisService;

    public DiagnosisController(DiagnosisService diagnosisService) {
        this.diagnosisService = diagnosisService;
    }

    @PostMapping
    public ResponseEntity<RunDiagnosisResponse> create(
            @PathVariable UUID runId,
            @RequestParam(defaultValue = "false") boolean force) {
        DiagnosisService.DiagnosisCreateResult result = diagnosisService.create(runId, force);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(result.response());
    }

    @GetMapping
    public RunDiagnosisResponse get(@PathVariable UUID runId) {
        return diagnosisService.get(runId);
    }
}
