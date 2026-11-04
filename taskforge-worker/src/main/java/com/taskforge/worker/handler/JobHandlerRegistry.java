package com.taskforge.worker.handler;

import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.JobType;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class JobHandlerRegistry {

    private final Map<JobType, JobHandler> handlers;

    public JobHandlerRegistry(List<JobHandler> handlers) {
        Objects.requireNonNull(handlers, "handlers must not be null");
        EnumMap<JobType, JobHandler> registered = new EnumMap<>(JobType.class);
        for (JobHandler handler : handlers) {
            Objects.requireNonNull(handler, "handler must not be null");
            for (JobType type : JobType.values()) {
                if (handler.supports(type) && registered.putIfAbsent(type, handler) != null) {
                    throw new IllegalStateException(
                            "Multiple handlers registered for job type " + type);
                }
            }
        }
        this.handlers = Map.copyOf(registered);
    }

    public JobHandler handlerFor(JobType jobType) {
        Objects.requireNonNull(jobType, "jobType must not be null");
        JobHandler handler = handlers.get(jobType);
        if (handler == null) {
            throw new IllegalStateException("No job handler registered for " + jobType);
        }
        return handler;
    }
}
