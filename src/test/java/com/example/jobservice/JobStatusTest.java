package com.example.jobservice;

import com.example.jobservice.domain.JobStatus;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static com.example.jobservice.domain.JobStatus.COMPLETED;
import static com.example.jobservice.domain.JobStatus.FAILED;
import static com.example.jobservice.domain.JobStatus.PENDING;
import static com.example.jobservice.domain.JobStatus.PROCESSING;
import static org.assertj.core.api.Assertions.assertThat;

class JobStatusTest {

    /**
     * The whole transition table, so the assertions below can cover every from/to pair rather than
     * the handful someone remembered to write down. A new JobStatus fails the completeness check
     * until its row is added here — which is the point: an unlisted status would otherwise silently
     * get whatever behaviour the switch happened to fall through to.
     */
    private static final Map<JobStatus, Set<JobStatus>> ALLOWED_TRANSITIONS = Map.of(
            PENDING, EnumSet.of(PROCESSING),
            PROCESSING, EnumSet.of(COMPLETED, FAILED, PENDING),
            COMPLETED, EnumSet.noneOf(JobStatus.class),
            FAILED, EnumSet.noneOf(JobStatus.class));

    @Test
    void everyStatusPairMatchesTheTransitionTable() {
        assertThat(ALLOWED_TRANSITIONS.keySet())
                .as("a new JobStatus must be given a row in the table above")
                .containsExactlyInAnyOrder(JobStatus.values());

        for (JobStatus from : JobStatus.values()) {
            for (JobStatus to : JobStatus.values()) {
                assertThat(from.canTransitionTo(to))
                        .as("%s -> %s", from, to)
                        .isEqualTo(ALLOWED_TRANSITIONS.get(from).contains(to));
            }
        }
    }

    @Test
    void terminalStatesHaveNoOutgoingTransitions() {
        for (JobStatus terminal : EnumSet.of(COMPLETED, FAILED)) {
            for (JobStatus next : JobStatus.values()) {
                assertThat(terminal.canTransitionTo(next))
                        .as("%s is terminal, so %s -> %s must be rejected; without this a failed job "
                                + "could re-enter the queue and retry forever", terminal, terminal, next)
                        .isFalse();
            }
        }
    }
}
