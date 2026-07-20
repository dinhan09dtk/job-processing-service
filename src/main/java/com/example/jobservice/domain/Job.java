package com.example.jobservice.domain;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "jobs")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Job {

    @Id
    private UUID id;

    @Column(nullable = false)
    private String type;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private JsonNode payload;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private JobStatus status;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    @Column(name = "error_message")
    private String errorMessage;

    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    @Column(name = "locked_by")
    private String lockedBy;

    @Column(name = "locked_at")
    private Instant lockedAt;

    @Version
    @Column(nullable = false)
    private long version;

    public static Job createPending(String type, JsonNode payload) {
        Job job = new Job();
        job.id = UUID.randomUUID();
        job.type = type;
        job.payload = payload;
        job.status = JobStatus.PENDING;
        job.retryCount = 0;
        return job;
    }

    public void markCompleted() {
        requireTransition(JobStatus.COMPLETED);
        this.status = JobStatus.COMPLETED;
        this.errorMessage = null;
        this.lockedBy = null;
        this.lockedAt = null;
    }

    public void recordFailure(String message, int maxRetryCount, Instant retryAt) {
        this.retryCount++;
        this.errorMessage = message;
        if (this.retryCount >= maxRetryCount) {
            requireTransition(JobStatus.FAILED);
            this.status = JobStatus.FAILED;
            this.nextRetryAt = null;
        } else {
            requireTransition(JobStatus.PENDING);
            this.status = JobStatus.PENDING;
            this.nextRetryAt = retryAt;
        }
        this.lockedBy = null;
        this.lockedAt = null;
    }

    /**
     * Terminal failure that skips the retry budget entirely — the attempt still counts, so
     * retryCount reflects how many times the job actually ran.
     */
    public void markFailedPermanently(String message) {
        this.retryCount++;
        this.errorMessage = message;
        requireTransition(JobStatus.FAILED);
        this.status = JobStatus.FAILED;
        this.nextRetryAt = null;
        this.lockedBy = null;
        this.lockedAt = null;
    }

    private void requireTransition(JobStatus next) {
        if (!this.status.canTransitionTo(next)) {
            throw new IllegalStateException(
                    "Illegal job status transition: " + this.status + " -> " + next);
        }
    }
}
