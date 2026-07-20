package com.example.jobservice;

import com.example.jobservice.domain.Job;
import com.example.jobservice.domain.JobStatus;
import com.example.jobservice.repository.JobRepository;
import com.example.jobservice.service.JobService;
import com.example.jobservice.service.StaleJobReaper;
import com.example.jobservice.support.AbstractPostgresIT;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class StaleJobReaperIT extends AbstractPostgresIT {

    @Autowired
    private JobService jobService;

    @Autowired
    private StaleJobReaper staleJobReaper;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void reclaimsJobStuckInProcessingPastTheTimeout() {
        Job job = jobService.createJob("EMAIL", objectMapper.createObjectNode());
        markProcessing(job.getId(), "crashed-worker", "-1 hour");

        int reclaimed = staleJobReaper.reclaimStaleJobs();

        assertThat(reclaimed).isEqualTo(1);
        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.PENDING);
        assertThat(reloaded.getRetryCount()).isEqualTo(1);
        assertThat(reloaded.getErrorMessage()).contains("timeout");
    }

    @Test
    void leavesRecentlyClaimedJobsUntouched() {
        Job job = jobService.createJob("EMAIL", objectMapper.createObjectNode());
        markProcessing(job.getId(), "active-worker", "+0 second");

        int reclaimed = staleJobReaper.reclaimStaleJobs();

        assertThat(reclaimed).isZero();
        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.PROCESSING);
    }

    private void markProcessing(UUID jobId, String workerId, String lockedAtOffset) {
        jdbcTemplate.update(
                "UPDATE jobs SET status = 'PROCESSING', locked_by = ?, locked_at = now() + interval '" + lockedAtOffset + "' WHERE id = ?",
                workerId, jobId);
    }
}
