package com.taskforge.worker.handler;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.JobType;

public final class ReportJobHandler implements JobHandler {

    @Override
    public boolean supports(JobType jobType) {
        return jobType == JobType.REPORT;
    }

    @Override
    public JobExecutionResult execute(JobExecutionContext context) throws JobExecutionException {
        throw JobExecutionException.nonRetryable("REPORT handler is not implemented yet");
    }
}
