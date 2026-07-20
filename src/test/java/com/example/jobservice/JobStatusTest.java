package com.example.jobservice;

import com.example.jobservice.domain.JobStatus;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JobStatusTest {

    @Test
    void pendingCanOnlyTransitionToProcessing() {
        assertThat(JobStatus.PENDING.canTransitionTo(JobStatus.PROCESSING)).isTrue();
        assertThat(JobStatus.PENDING.canTransitionTo(JobStatus.COMPLETED)).isFalse();
        assertThat(JobStatus.PENDING.canTransitionTo(JobStatus.FAILED)).isFalse();
        assertThat(JobStatus.PENDING.canTransitionTo(JobStatus.PENDING)).isFalse();
    }

    @Test
    void processingCanTransitionToCompletedFailedOrBackToPending() {
        assertThat(JobStatus.PROCESSING.canTransitionTo(JobStatus.COMPLETED)).isTrue();
        assertThat(JobStatus.PROCESSING.canTransitionTo(JobStatus.FAILED)).isTrue();
        assertThat(JobStatus.PROCESSING.canTransitionTo(JobStatus.PENDING)).isTrue();
        assertThat(JobStatus.PROCESSING.canTransitionTo(JobStatus.PROCESSING)).isFalse();
    }

    @Test
    void terminalStatesHaveNoOutgoingTransitions() {
        for (JobStatus terminal : new JobStatus[]{JobStatus.COMPLETED, JobStatus.FAILED}) {
            for (JobStatus next : JobStatus.values()) {
                assertThat(terminal.canTransitionTo(next)).as("%s -> %s", terminal, next).isFalse();
            }
        }
    }
}
