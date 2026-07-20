package com.example.jobservice.service.exception;

import java.util.Collection;

public class UnsupportedJobTypeException extends RuntimeException {

    public UnsupportedJobTypeException(String jobType, Collection<String> supportedTypes) {
        super("Unsupported job type '" + jobType + "'. Supported types: " + String.join(", ", supportedTypes));
    }
}
