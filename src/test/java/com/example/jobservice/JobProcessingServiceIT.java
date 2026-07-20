package com.example.jobservice;

import com.example.jobservice.config.JobProcessingProperties;
import com.example.jobservice.domain.Job;
import com.example.jobservice.domain.JobStatus;
import com.example.jobservice.repository.JobRepository;
import com.example.jobservice.service.JobProcessingService;
import com.example.jobservice.service.JobService;
import com.example.jobservice.service.ProcessingResult;
import com.example.jobservice.support.AbstractPostgresIT;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JobProcessingServiceIT extends AbstractPostgresIT {

    @Autowired
    private JobService jobService;

    @Autowired
    private JobProcessingService jobProcessingService;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobProcessingProperties properties;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void processPendingJobs_succeedsAndMarksJobCompleted() {
        Job job = jobService.createJob("EMAIL", payload(false));

        ProcessingResult result = jobProcessingService.processPendingJobs();

        assertThat(result.claimed()).isEqualTo(1);
        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failedRetryable()).isZero();
        assertThat(result.failedTerminal()).isZero();

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.COMPLETED);
        assertThat(reloaded.getErrorMessage()).isNull();
    }

    @Test
    void processPendingJobs_retriesFailedJobAndIncrementsRetryCount() {
        Job job = jobService.createJob("EMAIL", payload(true));

        ProcessingResult result = jobProcessingService.processPendingJobs();

        assertThat(result.failedRetryable()).isEqualTo(1);
        assertThat(result.failedTerminal()).isZero();

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.PENDING);
        assertThat(reloaded.getRetryCount()).isEqualTo(1);
        assertThat(reloaded.getErrorMessage()).isNotBlank();
        assertThat(reloaded.getNextRetryAt()).isNotNull();
    }

    @Test
    void processPendingJobs_marksJobFailedAfterMaxRetries() {
        Job job = jobService.createJob("EMAIL", payload(true));

        for (int attempt = 1; attempt <= properties.getMaxRetryCount(); attempt++) {
            ProcessingResult result = jobProcessingService.processPendingJobs();
            assertThat(result.claimed()).as("attempt %d should claim the job", attempt).isEqualTo(1);
        }

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(reloaded.getRetryCount()).isEqualTo(properties.getMaxRetryCount());

        // No infinite retry loop: a further process call must not reclaim the terminal job.
        ProcessingResult extraAttempt = jobProcessingService.processPendingJobs();
        assertThat(extraAttempt.claimed()).isZero();
    }

    @Test
    void processPendingJobs_honorsBackoffGateBeforeNextRetryAt() {
        Job job = jobService.createJob("EMAIL", payload(true));
        jobProcessingService.processPendingJobs();

        setNextRetryAtInFuture(job.getId());
        ProcessingResult tooEarly = jobProcessingService.processPendingJobs();
        assertThat(tooEarly.claimed())
                .as("job must not be reclaimed before its backoff window elapses")
                .isZero();

        setNextRetryAtInPast(job.getId());
        ProcessingResult afterBackoff = jobProcessingService.processPendingJobs();
        assertThat(afterBackoff.claimed())
                .as("job becomes eligible again once its backoff window has elapsed")
                .isEqualTo(1);
    }

    @Test
    void processPendingJobs_routesEachJobToTheProcessorForItsType() {
        Job email = jobService.createJob("EMAIL", payload(false));
        Job sms = jobService.createJob("SMS", payload(false));
        Job report = jobService.createJob("REPORT", payload(false));

        ProcessingResult result = jobProcessingService.processPendingJobs();

        assertThat(result.claimed()).isEqualTo(3);
        assertThat(result.succeeded()).isEqualTo(3);
        for (Job job : List.of(email, sms, report)) {
            assertThat(jobRepository.findById(job.getId()).orElseThrow().getStatus())
                    .as("job type %s", job.getType())
                    .isEqualTo(JobStatus.COMPLETED);
        }
    }

    @Test
    void processPendingJobs_failsPermanentlyWithoutSpendingTheRetryBudget() {
        ObjectNode permanentlyFailing = objectMapper.createObjectNode();
        permanentlyFailing.put("permanentFail", true);
        Job job = jobService.createJob("EMAIL", permanentlyFailing);

        ProcessingResult result = jobProcessingService.processPendingJobs();

        assertThat(result.failedTerminal()).isEqualTo(1);
        assertThat(result.failedRetryable()).isZero();

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(reloaded.getRetryCount())
                .as("terminal after a single attempt, not after exhausting maxRetryCount")
                .isEqualTo(1);
        assertThat(reloaded.getNextRetryAt()).isNull();

        assertThat(jobProcessingService.processPendingJobs().claimed()).isZero();
    }

    private void setNextRetryAtInFuture(UUID jobId) {
        jdbcTemplate.update("UPDATE jobs SET next_retry_at = now() + interval '1 hour' WHERE id = ?", jobId);
    }

    private void setNextRetryAtInPast(UUID jobId) {
        jdbcTemplate.update("UPDATE jobs SET next_retry_at = now() - interval '1 hour' WHERE id = ?", jobId);
    }

    private ObjectNode payload(boolean fail) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("fail", fail);
        return node;
    }
}
