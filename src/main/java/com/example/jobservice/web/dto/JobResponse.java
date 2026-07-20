package com.example.jobservice.web.dto;

import com.example.jobservice.domain.Job;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

public record JobResponse(
        UUID id,
        String type,
        JsonNode payload,
        String status,
        Instant createdAt,
        Instant updatedAt,
        int retryCount,
        String errorMessage) {

    public static JobResponse from(Job job) {
        return new JobResponse(
                job.getId(),
                job.getType(),
                job.getPayload(),
                job.getStatus().name(),
                job.getCreatedAt(),
                job.getUpdatedAt(),
                job.getRetryCount(),
                job.getErrorMessage());
    }
}
