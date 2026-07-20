package com.example.jobservice.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * The pool that runs the jobs of a claimed batch. Dedicated and explicitly bounded rather
 * than the common ForkJoinPool behind {@code parallelStream()}: job processing is I/O-bound,
 * and its concurrency has to be sized against the JDBC pool, not against CPU count.
 */
@Configuration
public class JobExecutionExecutorConfig {

    /**
     * Connections that must stay available while a batch is running: the claim transaction of
     * a concurrent processing cycle, the stale-job reaper, and the CRUD endpoints. Each job runs
     * in its own REQUIRES_NEW transaction, so parallelism translates one-for-one into connections.
     */
    static final int RESERVED_CONNECTIONS = 2;

    private static final int SHUTDOWN_AWAIT_SECONDS = 30;

    @Bean
    ThreadPoolTaskExecutor jobExecutionExecutor(JobProcessingProperties properties,
                                                HikariDataSource dataSource) {
        int parallelism = properties.getParallelism();
        validateParallelism(parallelism, dataSource.getMaximumPoolSize());

        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(parallelism);
        executor.setMaxPoolSize(parallelism);
        executor.setThreadNamePrefix("job-exec-");
        executor.setTaskDecorator(new JobContextTaskDecorator());
        // Without a drain on shutdown, in-flight jobs stay PROCESSING until the stale-job
        // reaper's processing-timeout-seconds elapses.
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(SHUTDOWN_AWAIT_SECONDS);
        executor.initialize();
        return executor;
    }

    private static void validateParallelism(int parallelism, int maximumPoolSize) {
        if (parallelism < 1) {
            throw new IllegalStateException(
                    "job.processing.parallelism must be at least 1 but was " + parallelism);
        }
        int allowed = maximumPoolSize - RESERVED_CONNECTIONS;
        if (parallelism > allowed) {
            throw new IllegalStateException(
                    "job.processing.parallelism (" + parallelism + ") must not exceed "
                            + allowed + " (spring.datasource.hikari.maximum-pool-size "
                            + maximumPoolSize + " minus " + RESERVED_CONNECTIONS
                            + " reserved connections); a batch would otherwise exhaust the pool");
        }
    }
}
