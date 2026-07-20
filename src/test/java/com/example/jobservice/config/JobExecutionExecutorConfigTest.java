package com.example.jobservice.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobExecutionExecutorConfigTest {

    private static final int POOL_SIZE = 10;
    private static final int MAX_ALLOWED_PARALLELISM = POOL_SIZE - JobExecutionExecutorConfig.RESERVED_CONNECTIONS;

    private final JobExecutionExecutorConfig config = new JobExecutionExecutorConfig();

    @Test
    void rejectsParallelismThatLeavesNoConnectionHeadroom() {
        assertThatThrownBy(() -> createExecutor(MAX_ALLOWED_PARALLELISM + 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("job.processing.parallelism");
    }

    @Test
    void rejectsParallelismBelowOne() {
        assertThatThrownBy(() -> createExecutor(0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 1");
    }

    @Test
    void acceptsParallelismUpToTheHeadroomLimit() {
        ThreadPoolTaskExecutor executor = createExecutor(MAX_ALLOWED_PARALLELISM);
        try {
            assertThat(executor.getMaxPoolSize()).isEqualTo(MAX_ALLOWED_PARALLELISM);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void propagatesLoggingContextToThePoolThread() throws Exception {
        ThreadPoolTaskExecutor executor = createExecutor(1);
        MDC.put("correlationId", "cid-1");
        MDC.put("workerId", "worker-1");
        try {
            CompletableFuture<Map<String, String>> contextOnPoolThread =
                    CompletableFuture.supplyAsync(MDC::getCopyOfContextMap, executor);

            assertThat(contextOnPoolThread.get(5, TimeUnit.SECONDS))
                    .containsEntry("correlationId", "cid-1")
                    .containsEntry("workerId", "worker-1");

            MDC.clear();
            CompletableFuture<Map<String, String>> contextOfLaterTask =
                    CompletableFuture.supplyAsync(MDC::getCopyOfContextMap, executor);
            assertThat(contextOfLaterTask.get(5, TimeUnit.SECONDS))
                    .as("a reused pool thread must not inherit the previous task's context")
                    .isNullOrEmpty();
        } finally {
            MDC.clear();
            executor.shutdown();
        }
    }

    private ThreadPoolTaskExecutor createExecutor(int parallelism) {
        JobProcessingProperties properties = new JobProcessingProperties();
        properties.setParallelism(parallelism);
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setMaximumPoolSize(POOL_SIZE);
        return config.jobExecutionExecutor(properties, dataSource);
    }
}
