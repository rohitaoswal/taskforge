package com.taskforge.worker.handler;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.model.JobType;
import com.taskforge.core.validation.HttpAllowListPolicy;
import com.taskforge.worker.execution.BufferedJobLogger;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JobHandlerRegistryTest {

    private final HttpJobHandler httpHandler =
            new HttpJobHandler(new HttpAllowListPolicy(List.of("example.com")));

    @Test
    void selectsHandlerByJobType() {
        JobHandlerRegistry registry =
                new JobHandlerRegistry(
                        List.of(httpHandler, new EmailJobHandler(), new ReportJobHandler()));

        assertInstanceOf(HttpJobHandler.class, registry.handlerFor(JobType.HTTP));
        assertInstanceOf(EmailJobHandler.class, registry.handlerFor(JobType.EMAIL));
        assertInstanceOf(ReportJobHandler.class, registry.handlerFor(JobType.REPORT));
    }

    @Test
    void emailAndReportHandlersFailWithNotImplementedMessage() {
        JobHandlerRegistry registry =
                new JobHandlerRegistry(List.of(new EmailJobHandler(), new ReportJobHandler()));
        JobExecutionContext context =
                new JobExecutionContext(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        1,
                        JobType.EMAIL,
                        Map.of(),
                        10,
                        new BufferedJobLogger(Clock.systemUTC()));

        Exception email = assertThrows(JobExecutionException.class, () -> registry.handlerFor(JobType.EMAIL).execute(context));
        Exception report = assertThrows(JobExecutionException.class, () -> registry.handlerFor(JobType.REPORT).execute(context));

        assertTrue(email.getMessage().contains("not implemented"));
        assertTrue(report.getMessage().contains("not implemented"));
    }

    @Test
    void rejectsDuplicateHandlersAndMissingHandler() {
        assertThrows(
                IllegalStateException.class,
                () -> new JobHandlerRegistry(List.of(httpHandler, httpHandler)));

        JobHandlerRegistry empty = new JobHandlerRegistry(List.of());
        assertThrows(IllegalStateException.class, () -> empty.handlerFor(JobType.HTTP));
    }
}
