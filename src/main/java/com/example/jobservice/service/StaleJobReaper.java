package com.example.jobservice.service;

import com.example.jobservice.config.JobProcessingProperties;
import com.example.jobservice.domain.Job;
import com.example.jobservice.repository.JobRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * Recovers jobs left stuck in PROCESSING because the worker that claimed
 * them crashed (or was killed) before it could record an outcome. Without
 * this sweep, such a job would sit in PROCESSING forever since only PENDING
 * jobs are eligible for claiming.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StaleJobReaper {

    private final JobRepository jobRepository;
    private final JobProcessingProperties properties;

    @Transactional
    public int reclaimStaleJobs() {
        List<Job> staleJobs = jobRepository.findJobsWithExpiredLease(properties.getProcessingTimeoutSeconds());

        for (Job job : staleJobs) {
            String message = "Reclaimed after exceeding processing timeout of "
                    + properties.getProcessingTimeoutSeconds() + "s (worker likely crashed)";
            job.recordFailure(message, properties.getMaxRetryCount(), Instant.now());
            log.warn("Reclaimed stale job {} (retry {}/{})", job.getId(), job.getRetryCount(),
                    properties.getMaxRetryCount());
        }
        return staleJobs.size();
    }
}
