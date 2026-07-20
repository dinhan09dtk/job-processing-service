package com.example.jobservice.domain;

import java.util.Set;

public enum JobStatus {
    PENDING,
    PROCESSING,
    COMPLETED,
    FAILED;

    private static final Set<JobStatus> PENDING_NEXT = Set.of(PROCESSING);
    private static final Set<JobStatus> PROCESSING_NEXT = Set.of(COMPLETED, FAILED, PENDING);

    public boolean canTransitionTo(JobStatus next) {
        return switch (this) {
            case PENDING -> PENDING_NEXT.contains(next);
            case PROCESSING -> PROCESSING_NEXT.contains(next);
            case COMPLETED, FAILED -> false;
        };
    }
}
