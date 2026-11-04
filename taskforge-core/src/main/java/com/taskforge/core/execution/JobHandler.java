package com.taskforge.core.execution;

import com.taskforge.core.model.JobType;

public interface JobHandler {

    boolean supports(JobType jobType);

    JobExecutionResult execute(JobExecutionContext context) throws Exception;
}
