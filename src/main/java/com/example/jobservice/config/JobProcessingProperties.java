package com.example.jobservice.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "job.processing")
public class JobProcessingProperties {

    /** A job is marked FAILED once its retryCount reaches this. */
    private int maxRetryCount = 3;

    /** Applies per process-endpoint call and per scheduler tick, not globally. */
    private int batchSize = 20;

    /** Jobs of one claimed batch run concurrently on this many threads; 1 keeps processing sequential. */
    private int parallelism = 4;

    /** Backoff grows exponentially: base * 2^retryCount. */
    private long retryBackoffBaseSeconds = 30;

    /** Past this, StaleJobReaper returns the job to PENDING and counts a failed attempt. */
    private long processingTimeoutSeconds = 300;

    private final Scheduler scheduler = new Scheduler();

    @Getter
    @Setter
    public static class Scheduler {

        /** When false, jobs are only processed via POST /api/jobs/process. */
        private boolean enabled = true;

        /** Measured end of one poll to start of the next, so slow polls never overlap. */
        private long fixedDelayMs = 5000;

        /** Lets application startup settle before the first claim. */
        private long initialDelayMs = 5000;

        /** Independent of fixedDelayMs; sweeping faster than processingTimeoutSeconds gains nothing. */
        private long reaperFixedDelayMs = 60_000;
    }
}
