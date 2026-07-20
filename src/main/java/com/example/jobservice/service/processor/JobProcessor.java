package com.example.jobservice.service.processor;

import com.example.jobservice.domain.Job;
import com.example.jobservice.service.exception.JobProcessingException;
import com.example.jobservice.service.exception.PermanentJobProcessingException;

/**
 * Executes the work for one job type. Adding a new type means adding one implementation and
 * nothing else — {@link JobProcessorRegistry} discovers it and routes by {@link #jobType()}.
 *
 * <p>Throw {@link JobProcessingException} when a retry could plausibly succeed (provider timeout,
 * connection reset) and {@link PermanentJobProcessingException} when it never will (payload
 * missing a required field, recipient rejected as invalid).
 */
public interface JobProcessor {

    /** Value of {@code Job.type} this processor handles; must be unique across all processors. */
    String jobType();

    void process(Job job) throws JobProcessingException;
}
