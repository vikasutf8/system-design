package com.example.scheduler.job.repository;

import java.time.Instant;
import java.util.UUID;

public record ScheduledJob(
        UUID id,
        String type,
        String payload,
        int attempts,
        int maxAttempts,
        long generation,
        Instant scheduledAt
) {
}
