package com.example.jobservice.service;

import com.example.jobservice.domain.Job;
import com.example.jobservice.repository.JobRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * Isolated in its own transaction (REQUIRES_NEW) so the claim commits and
 * releases its row locks immediately, before any job's actual processing
 * (which may be slow) begins.
 */
@Service
@RequiredArgsConstructor
public class JobClaimService {

    private final JobRepository jobRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    List<Job> claim(String workerId, int batchSize) {
        return jobRepository.claimPendingJobs(workerId, batchSize, Instant.now());
    }
}
