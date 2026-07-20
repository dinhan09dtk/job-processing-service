package com.example.jobservice.service;

import com.example.jobservice.config.JobProcessingProperties;
import com.example.jobservice.domain.Job;
import com.example.jobservice.domain.JobStatus;
import com.example.jobservice.repository.JobRepository;
import com.example.jobservice.service.exception.PermanentJobProcessingException;
import com.example.jobservice.service.processor.JobProcessorRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Processes exactly one already-claimed job, in its own transaction
 * (REQUIRES_NEW) so a failure on one job can never roll back the outcome
 * of any other job claimed in the same batch.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class JobExecutionService {

    private final JobRepository jobRepository;
    private final JobProcessorRegistry jobProcessorRegistry;
    private final JobProcessingProperties properties;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ProcessingOutcome processOne(UUID jobId) {
        Job job = jobRepository.findById(jobId)
                .orElseThrow(() -> new IllegalStateException("Claimed job vanished: " + jobId));
        try {
            jobProcessorRegistry.processorFor(job.getType()).process(job);
            job.markCompleted();
            log.info("Job {} completed", jobId);
            return ProcessingOutcome.SUCCEEDED;
        } catch (PermanentJobProcessingException ex) {
            job.markFailedPermanently(ex.getMessage());
            log.warn("Job {} failed permanently on attempt {}, not retrying: {}",
                    jobId, job.getRetryCount(), ex.getMessage());
            return ProcessingOutcome.FAILED_TERMINAL;
        } catch (RuntimeException ex) {
            // A single job's processor blowing up must not abort the batch, so any
            // runtime failure here is captured as a retryable/terminal job outcome.
            Instant retryAt = Instant.now().plusSeconds(backoffSeconds(job.getRetryCount()));
            job.recordFailure(ex.getMessage(), properties.getMaxRetryCount(), retryAt);
            boolean terminal = job.getStatus() == JobStatus.FAILED;
            log.warn("Job {} failed (attempt {}/{}): {}", jobId, job.getRetryCount(),
                    properties.getMaxRetryCount(), ex.getMessage());
            return terminal ? ProcessingOutcome.FAILED_TERMINAL : ProcessingOutcome.RETRYING;
        }
    }

    private long backoffSeconds(int retryCount) {
        return properties.getRetryBackoffBaseSeconds() * (1L << retryCount);
    }
}
