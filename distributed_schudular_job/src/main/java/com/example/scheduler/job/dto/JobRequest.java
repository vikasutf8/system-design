package com.example.scheduler.job.dto;

import tools.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public record JobRequest(
        @Schema(description = "Executor type", example = "NOOP")
        @NotBlank @Size(max = 64) String type,

        @Schema(description = "Executor-specific payload",
                example = "{\"prompt\":\"Summarize the deployment checklist\"}")
        @NotNull JsonNode payload,

        @Schema(description = "Optional execution time; omitted means immediately", example = "2026-11-04T10:00:00Z")
        Instant scheduledAt,

        @Schema(description = "Maximum attempts, 1-20", example = "3")
        @Min(1) @Max(20) Integer maxAttempts
) {
}
