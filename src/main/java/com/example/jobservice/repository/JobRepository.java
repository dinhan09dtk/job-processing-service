package com.example.jobservice.repository;

import com.example.jobservice.domain.Job;
import com.example.jobservice.domain.JobStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface JobRepository extends JpaRepository<Job, UUID> {

    Page<Job> findByStatus(JobStatus status, Pageable pageable);

    /**
     * Jobs whose PROCESSING lease has expired. The cutoff is computed by the database so both
     * sides of the comparison come from one clock: {@code locked_at} is written by
     * {@link #claimPendingJobs} using SQL {@code now()}, so a JVM-side threshold would drift
     * against it by the host-to-container clock skew.
     */
    @Query(value = """
            SELECT * FROM jobs
            WHERE status = 'PROCESSING'
              AND locked_at < now() - make_interval(secs => CAST(:timeoutSeconds AS double precision))
            """, nativeQuery = true)
    List<Job> findJobsWithExpiredLease(@Param("timeoutSeconds") long timeoutSeconds);

    /**
     * Atomically claims a batch of eligible PENDING jobs for this worker.
     * {@code FOR UPDATE SKIP LOCKED} makes concurrent callers claim disjoint rows;
     * the {@code status = 'PENDING'} predicate inside the locked read is what
     * actually prevents double-processing, not the row lock itself.
     *
     * <p>The backoff gate compares against the caller-supplied {@code now} rather than SQL
     * {@code now()} because {@code next_retry_at} is written from the application clock. Comparing
     * it to the database clock instead makes eligibility depend on the skew between the two
     * (measured at ~21ms against a Dockerised Postgres), so a zero backoff would not mean
     * "retry immediately".
     */
    @Query(value = """
            UPDATE jobs
            SET status = 'PROCESSING',
                locked_by = :workerId,
                locked_at = now(),
                updated_at = now(),
                version = version + 1
            WHERE id IN (
                SELECT id FROM jobs
                WHERE status = 'PENDING'
                  AND (next_retry_at IS NULL OR next_retry_at <= :now)
                ORDER BY created_at
                FOR UPDATE SKIP LOCKED
                LIMIT :batchSize
            )
            RETURNING *
            """, nativeQuery = true)
    List<Job> claimPendingJobs(@Param("workerId") String workerId,
                               @Param("batchSize") int batchSize,
                               @Param("now") Instant now);
}
