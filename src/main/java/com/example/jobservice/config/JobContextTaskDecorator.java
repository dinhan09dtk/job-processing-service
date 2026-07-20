package com.example.jobservice.config;

import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;
import org.springframework.core.task.support.ContextPropagatingTaskDecorator;

import java.util.Map;

/**
 * Carries the submitting thread's logging and tracing context onto the thread that
 * actually runs the task. Both MDC and the Micrometer observation scope are thread-locals,
 * so without this every log line written while a job runs would lose its
 * {@code traceId}/{@code spanId}/{@code correlationId}/{@code workerId}.
 *
 * <p>The task is left with the worker thread's context exactly as it found it, since pool
 * threads are reused and a leaked entry would silently mislabel the next task's log lines.
 */
class JobContextTaskDecorator implements TaskDecorator {

    private final TaskDecorator observationDecorator = new ContextPropagatingTaskDecorator();

    @Override
    public Runnable decorate(Runnable task) {
        Map<String, String> submitterContext = MDC.getCopyOfContextMap();
        Runnable observed = observationDecorator.decorate(task);
        return () -> {
            Map<String, String> workerContext = MDC.getCopyOfContextMap();
            applyContext(submitterContext);
            try {
                observed.run();
            } finally {
                applyContext(workerContext);
            }
        };
    }

    private static void applyContext(Map<String, String> context) {
        if (context == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(context);
        }
    }
}
