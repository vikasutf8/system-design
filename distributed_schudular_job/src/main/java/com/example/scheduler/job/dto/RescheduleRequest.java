package com.example.scheduler.job.dto;

import jakarta.validation.constraints.NotNull;

import java.time.Instant;

public record RescheduleRequest(
        @NotNull Instant scheduledAt,
        boolean resetAttempts
) {
}
