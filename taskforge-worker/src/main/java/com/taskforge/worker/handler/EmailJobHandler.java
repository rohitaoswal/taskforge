package com.taskforge.worker.handler;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.JobType;

public final class EmailJobHandler implements JobHandler {

    @Override
    public boolean supports(JobType jobType) {
        return jobType == JobType.EMAIL;
    }

    @Override
    public JobExecutionResult execute(JobExecutionContext context) throws JobExecutionException {
        throw JobExecutionException.nonRetryable("EMAIL handler is not implemented yet");
    }
}
