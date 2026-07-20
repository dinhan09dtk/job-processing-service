package com.example.jobservice;

import com.example.jobservice.domain.Job;
import com.example.jobservice.domain.JobStatus;
import com.example.jobservice.repository.JobRepository;
import com.example.jobservice.service.processor.EmailJobProcessor;
import com.example.jobservice.service.JobService;
import com.example.jobservice.support.AbstractPostgresIT;
import com.example.jobservice.web.dto.ProcessResultResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.client.TestRestTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * The acceptance test for the "important senior-level requirement": the same
 * job must never be processed twice when POST /api/jobs/process is called
 * concurrently.
 */
class ConcurrentProcessingIT extends AbstractPostgresIT {

    private static final int JOB_COUNT = 30;
    private static final int CONCURRENT_CALLERS = 8;

    @Autowired
    private JobService jobService;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    /** Spies the EMAIL processor specifically, since jobs are seeded with that type. */
    @SpyBean
    private EmailJobProcessor jobProcessor;

    private final Map<UUID, AtomicInteger> invocationsPerJob = new ConcurrentHashMap<>();

    @Test
    void concurrentProcessCallsNeverProcessTheSameJobTwice() throws Exception {
        Mockito.doAnswer(invocation -> {
            Job job = invocation.getArgument(0);
            invocationsPerJob.computeIfAbsent(job.getId(), id -> new AtomicInteger()).incrementAndGet();
            return invocation.callRealMethod();
        }).when(jobProcessor).process(any());

        List<UUID> jobIds = IntStream.range(0, JOB_COUNT)
                .mapToObj(i -> jobService.createJob("EMAIL", objectMapper.createObjectNode()).getId())
                .toList();

        AtomicInteger totalClaimed = new AtomicInteger();
        fireConcurrentProcessCalls(totalClaimed);

        // Mop up anything the initial burst left PENDING (batch-size limits, timing) so
        // the completeness assertions below are deterministic regardless of scheduling.
        for (int i = 0; i < 5 && pendingCount() > 0; i++) {
            totalClaimed.addAndGet(callProcessOnce());
        }

        assertThat(totalClaimed.get())
                .as("every job must be claimed by exactly one caller, in total across all calls")
                .isEqualTo(JOB_COUNT);

        assertThat(invocationsPerJob).hasSize(JOB_COUNT);
        invocationsPerJob.forEach((jobId, count) ->
                assertThat(count.get()).as("job %s processed more than once", jobId).isEqualTo(1));

        List<Job> reloaded = jobRepository.findAllById(jobIds);
        assertThat(reloaded).hasSize(JOB_COUNT);
        assertThat(reloaded).allSatisfy(job -> assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED));
    }

    private void fireConcurrentProcessCalls(AtomicInteger totalClaimed) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(CONCURRENT_CALLERS);
        CountDownLatch startLatch = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = IntStream.range(0, CONCURRENT_CALLERS)
                    .mapToObj(i -> executor.submit(() -> {
                        startLatch.await();
                        return callProcessOnce();
                    }))
                    .toList();

            startLatch.countDown();
            for (Future<Integer> future : futures) {
                totalClaimed.addAndGet(future.get(30, TimeUnit.SECONDS));
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            executor.shutdownNow();
        }
    }

    private int callProcessOnce() {
        ProcessResultResponse result = restTemplate.postForObject("/api/jobs/process", null, ProcessResultResponse.class);
        return result.claimed();
    }

    private long pendingCount() {
        return jobRepository.findByStatus(JobStatus.PENDING,
                org.springframework.data.domain.PageRequest.of(0, JOB_COUNT)).getTotalElements();
    }
}
