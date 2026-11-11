package com.taskforge.worker.handler;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.JobType;
import com.taskforge.core.validation.HttpAllowListPolicy;
import java.util.List;
import org.junit.jupiter.api.Test;

class JobHandlerRegistryTest {

    private final HttpJobHandler httpHandler =
            new HttpJobHandler(new HttpAllowListPolicy(List.of("example.com")));

    @Test
    void selectsHandlerByJobType() {
        JobHandler email = handler(JobType.EMAIL);
        JobHandler report = handler(JobType.REPORT);
        JobHandlerRegistry registry =
                new JobHandlerRegistry(List.of(httpHandler, email, report));

        assertSame(httpHandler, registry.handlerFor(JobType.HTTP));
        assertSame(email, registry.handlerFor(JobType.EMAIL));
        assertSame(report, registry.handlerFor(JobType.REPORT));
    }

    @Test
    void rejectsDuplicateHandlersAndMissingHandler() {
        assertThrows(
                IllegalStateException.class,
                () -> new JobHandlerRegistry(List.of(httpHandler, httpHandler)));

        JobHandlerRegistry empty = new JobHandlerRegistry(List.of());
        assertThrows(IllegalStateException.class, () -> empty.handlerFor(JobType.HTTP));
    }

    private static JobHandler handler(JobType type) {
        return new JobHandler() {
            @Override
            public boolean supports(JobType jobType) {
                return jobType == type;
            }

            @Override
            public JobExecutionResult execute(
                    com.taskforge.core.execution.JobExecutionContext context) {
                return JobExecutionResult.of("test");
            }
        };
    }
}
