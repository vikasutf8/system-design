package com.example.scheduler.job.dto;

import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.entity.JobStatus;

import java.time.Instant;
import java.util.UUID;

public record JobResponse(
        UUID jobId,
        String type,
        JobStatus status,
        int attempts,
        int maxAttempts,
        long generation,
        Instant scheduledAt,
        String lastError,
        Instant createdAt,
        Instant updatedAt
) {

    public static JobResponse from(Job job) {
        return new JobResponse(
                job.getId(),
                job.getType(),
                job.getStatus(),
                job.getAttempts(),
                job.getMaxAttempts(),
                job.getGeneration(),
                job.getScheduledAt(),
                job.getLastError(),
                job.getCreatedAt(),
                job.getUpdatedAt()
        );
    }
}
