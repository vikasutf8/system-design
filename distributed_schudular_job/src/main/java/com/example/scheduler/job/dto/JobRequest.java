package com.example.scheduler.job.dto;

import tools.jackson.databind.JsonNode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public record JobRequest(
        @NotBlank @Size(max = 64) String type,
        @NotNull JsonNode payload,
        Instant scheduledAt,
        @Min(1) @Max(20) Integer maxAttempts
) {
}
