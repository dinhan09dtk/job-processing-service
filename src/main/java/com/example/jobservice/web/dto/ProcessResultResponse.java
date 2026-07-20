package com.example.jobservice.web.dto;

public record ProcessResultResponse(
        int claimed,
        int succeeded,
        int failedRetryable,
        int failedTerminal,
        long durationMs) {
}
