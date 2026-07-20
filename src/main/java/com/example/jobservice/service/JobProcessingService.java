package com.example.jobservice.service;

import com.example.jobservice.config.JobProcessingProperties;
import com.example.jobservice.domain.Job;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Orchestrates one "process pending jobs" cycle: claim a batch, then process
 * each claimed job independently. Split into two collaborator beans
 * ({@link JobClaimService}, {@link JobExecutionService}) because Spring's
 * {@code @Transactional(REQUIRES_NEW)} only applies across bean boundaries,
 * not on self-invocation.
 *
 * <p>The claimed jobs run on a bounded executor rather than on the calling thread.
 * Exactly-once processing is unaffected: ownership was already decided by the claim,
 * so how many threads then work through the batch cannot change it.
 */
@Service
@Slf4j
public class JobProcessingService {

    private static final String MDC_WORKER_ID = "workerId";
    private static final String MDC_JOB_ID = "jobId";

    private final JobClaimService jobClaimService;
    private final JobExecutionService jobExecutionService;
    private final JobProcessingProperties properties;
    private final MeterRegistry meterRegistry;
    private final Executor jobExecutionExecutor;
    private final String workerId;

    public JobProcessingService(JobClaimService jobClaimService,
                                JobExecutionService jobExecutionService,
                                JobProcessingProperties properties,
                                MeterRegistry meterRegistry,
                                @Qualifier("jobExecutionExecutor") Executor jobExecutionExecutor) {
        this.jobClaimService = jobClaimService;
        this.jobExecutionService = jobExecutionService;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.jobExecutionExecutor = jobExecutionExecutor;
        this.workerId = generateWorkerId();
    }

    public ProcessingResult processPendingJobs() {
        Timer.Sample sample = Timer.start(meterRegistry);
        MDC.put(MDC_WORKER_ID, workerId);
        try {
            List<Job> claimedJobs = jobClaimService.claim(workerId, properties.getBatchSize());
            log.info("Claimed {} job(s)", claimedJobs.size());

            List<CompletableFuture<ProcessingOutcome>> futures = claimedJobs.stream()
                    .map(job -> CompletableFuture.supplyAsync(() -> process(job.getId()), jobExecutionExecutor))
                    .toList();

            // allOf first: joining the futures one by one would abandon jobs still running
            // on the pool as soon as one of them failed.
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            List<ProcessingOutcome> outcomes = futures.stream().map(CompletableFuture::join).toList();

            long durationMs = durationMs(sample);
            return new ProcessingResult(
                    claimedJobs.size(),
                    CollectionUtils.cardinality(ProcessingOutcome.SUCCEEDED, outcomes),
                    CollectionUtils.cardinality(ProcessingOutcome.RETRYING, outcomes),
                    CollectionUtils.cardinality(ProcessingOutcome.FAILED_TERMINAL, outcomes),
                    durationMs);
        } finally {
            MDC.remove(MDC_WORKER_ID);
        }
    }

    private ProcessingOutcome process(UUID jobId) {
        MDC.put(MDC_JOB_ID, jobId.toString());
        try {
            ProcessingOutcome outcome = jobExecutionService.processOne(jobId);
            meterRegistry.counter("jobs.processed", "outcome", outcome.name()).increment();
            return outcome;
        } finally {
            MDC.remove(MDC_JOB_ID);
        }
    }

    private long durationMs(Timer.Sample sample) {
        Timer timer = Timer.builder("jobs.process.batch").register(meterRegistry);
        return sample.stop(timer) / 1_000_000;
    }

    private static String generateWorkerId() {
        return "worker-" + StringUtils.left(UUID.randomUUID().toString(), 8);
    }
}
