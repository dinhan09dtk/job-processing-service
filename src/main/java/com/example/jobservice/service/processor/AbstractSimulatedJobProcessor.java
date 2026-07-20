package com.example.jobservice.service.processor;

import com.example.jobservice.domain.Job;
import com.example.jobservice.service.exception.JobProcessingException;
import com.example.jobservice.service.exception.PermanentJobProcessingException;

/**
 * Keeps the assessment's simulated-processing rules in one place so each concrete processor is
 * only its own business logic: {@code "fail": true} in the payload simulates a retryable failure,
 * {@code "permanentFail": true} simulates one that retrying cannot fix.
 *
 * <p>Real processors would drop this base class and talk to their provider directly.
 */
public abstract class AbstractSimulatedJobProcessor implements JobProcessor {

    @Override
    public void process(Job job) throws JobProcessingException {
        if (job.getPayload().path("permanentFail").asBoolean(false)) {
            throw new PermanentJobProcessingException(
                    "Simulated permanent failure for job type '" + jobType() + "'");
        }
        if (job.getPayload().path("fail").asBoolean(false)) {
            throw new JobProcessingException("Simulated failure for job type '" + jobType() + "'");
        }
        doProcess(job);
    }

    /** The work this job type actually performs; the simulated failure gates run before it. */
    protected abstract void doProcess(Job job);
}
