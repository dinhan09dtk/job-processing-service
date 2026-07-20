package com.example.jobservice.service;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Continuously drives job processing in the background, on top of the
 * manual {@code POST /api/jobs/process} endpoint. Disabled in tests
 * (job.processing.scheduler.enabled=false) so test assertions stay
 * deterministic instead of racing a background tick.
 *
 * <p>Each tick runs inside an {@link Observation}: scheduled work has no incoming
 * request to inherit trace context from, so without an explicit root span its log
 * lines would carry empty trace/span ids and be impossible to correlate.
 */
@Component
@ConditionalOnProperty(prefix = "job.processing.scheduler", name = "enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class JobPollingScheduler {

    private final JobProcessingService jobProcessingService;
    private final StaleJobReaper staleJobReaper;
    private final ObservationRegistry observationRegistry;

    @Scheduled(initialDelayString = "${job.processing.scheduler.initial-delay-ms}",
            fixedDelayString = "${job.processing.scheduler.fixed-delay-ms}")
    void pollAndProcess() {
        Observation.createNotStarted("jobs.scheduled-poll", observationRegistry).observe(() -> {
            ProcessingResult result = jobProcessingService.processPendingJobs();
            if (result.claimed() > 0) {
                log.info("Scheduled poll: {}", result);
            }
        });
    }

    @Scheduled(initialDelayString = "${job.processing.scheduler.initial-delay-ms}",
            fixedDelayString = "${job.processing.scheduler.reaper-fixed-delay-ms}")
    void reapStaleJobs() {
        Observation.createNotStarted("jobs.stale-reap", observationRegistry).observe(() -> {
            int reclaimed = staleJobReaper.reclaimStaleJobs();
            if (reclaimed > 0) {
                log.warn("Reclaimed {} stale job(s)", reclaimed);
            }
        });
    }
}
