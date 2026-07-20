package com.example.jobservice.service.exception;

/**
 * Signals a failure that retrying cannot fix — malformed payload, a recipient the provider
 * rejects outright, no processor registered for the job type. The job goes straight to FAILED
 * instead of consuming its retry budget.
 */
public class PermanentJobProcessingException extends RuntimeException {

    public PermanentJobProcessingException(String message) {
        super(message);
    }
}
