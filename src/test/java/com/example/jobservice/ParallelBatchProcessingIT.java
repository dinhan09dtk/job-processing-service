package com.example.jobservice;

import com.example.jobservice.config.JobProcessingProperties;
import com.example.jobservice.domain.JobStatus;
import com.example.jobservice.repository.JobRepository;
import com.example.jobservice.service.processor.EmailJobProcessor;
import com.example.jobservice.service.JobProcessingService;
import com.example.jobservice.service.JobService;
import com.example.jobservice.service.ProcessingResult;
import com.example.jobservice.support.AbstractPostgresIT;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * Proves the jobs of one claimed batch really overlap instead of running one after another.
 * The wall-clock assertion carries a deliberately wide margin; the peak-concurrency assertion
 * is the one that fails deterministically if parallelism is lost.
 */
class ParallelBatchProcessingIT extends AbstractPostgresIT {

    private static final int JOB_COUNT = 8;
    private static final Duration PER_JOB_DELAY = Duration.ofMillis(300);

    @Autowired
    private JobService jobService;

    @Autowired
    private JobProcessingService jobProcessingService;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobProcessingProperties properties;

    @Autowired
    private ObjectMapper objectMapper;

    @SpyBean
    private EmailJobProcessor jobProcessor;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger peakInFlight = new AtomicInteger();

    @Test
    void batchJobsRunConcurrentlyOnTheExecutor() {
        int parallelism = properties.getParallelism();
        assertThat(parallelism).as("this test is meaningless with parallelism 1").isGreaterThan(1);

        Mockito.doAnswer(invocation -> {
            peakInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(PER_JOB_DELAY);
                return invocation.callRealMethod();
            } finally {
                inFlight.decrementAndGet();
            }
        }).when(jobProcessor).process(any());

        IntStream.range(0, JOB_COUNT)
                .forEach(i -> jobService.createJob("EMAIL", objectMapper.createObjectNode()));

        long startedAt = System.nanoTime();
        ProcessingResult result = jobProcessingService.processPendingJobs();
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;

        assertThat(result.claimed()).isEqualTo(JOB_COUNT);
        assertThat(result.succeeded()).isEqualTo(JOB_COUNT);

        assertThat(peakInFlight.get())
                .as("jobs of one batch must overlap, not run one after another")
                .isGreaterThan(1);

        long sequentialMs = JOB_COUNT * PER_JOB_DELAY.toMillis();
        long expectedMs = (long) Math.ceil((double) JOB_COUNT / parallelism) * PER_JOB_DELAY.toMillis();
        assertThat(elapsedMs)
                .as("batch took %d ms; sequential would be %d ms, ideal parallel %d ms",
                        elapsedMs, sequentialMs, expectedMs)
                .isLessThan((sequentialMs + expectedMs) / 2);

        assertThat(jobRepository.findAll())
                .hasSize(JOB_COUNT)
                .allSatisfy(job -> assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED));
    }
}
