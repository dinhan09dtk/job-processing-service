package com.example.jobservice.service;

public record ProcessingResult(
        int claimed,
        int succeeded,
        int failedRetryable,
        int failedTerminal,
        long durationMs) {
}
