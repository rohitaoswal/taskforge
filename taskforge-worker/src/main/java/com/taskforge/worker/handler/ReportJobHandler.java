package com.taskforge.worker.handler;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.JobType;
import com.taskforge.core.persistence.ReportDataReader;
import java.util.Objects;

public final class ReportJobHandler implements JobHandler {

    private final ReportDataReader reportDataReader;

    public ReportJobHandler(ReportDataReader reportDataReader) {
        this.reportDataReader =
                Objects.requireNonNull(reportDataReader, "reportDataReader must not be null");
    }

    @Override
    public boolean supports(JobType jobType) {
        return jobType == JobType.REPORT;
    }

    @Override
    public JobExecutionResult execute(JobExecutionContext context) throws JobExecutionException {
        Object rawName = context.params().get("reportName");
        if (!(rawName instanceof String reportName) || reportName.isBlank()) {
            throw JobExecutionException.nonRetryable("REPORT reportName is required");
        }
        String normalized = reportName.trim();
        if (!ReportDataReader.REPORT_NAMES.contains(normalized)) {
            throw JobExecutionException.nonRetryable(
                    "REPORT definition is not supported: " + normalized);
        }
        String csv = reportDataReader.buildCsv(normalized, context.runId());
        context.logger().info("Generated built-in REPORT " + normalized);
        return new JobExecutionResult("REPORT " + normalized + " generated", csv);
    }
}
