package com.example.scheduler.job.repository;

import java.time.Instant;
import java.util.UUID;

public record RunningJob(
        UUID id,
        String type,
        String payload,
        int attempts,
        int maxAttempts,
        long generation,
        Instant lockedUntil
) {
}
