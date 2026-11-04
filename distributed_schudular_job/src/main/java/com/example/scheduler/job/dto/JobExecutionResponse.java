package com.example.scheduler.job.dto;

import com.example.scheduler.job.entity.JobExecution;

import java.time.Instant;

public record JobExecutionResponse(
        Long id,
        long generation,
        int attempt,
        String workerId,
        Instant startedAt,
        Instant finishedAt,
        String result,
        String errorClass,
        String error
) {

    public static JobExecutionResponse from(JobExecution execution) {
        return new JobExecutionResponse(
                execution.getId(),
                execution.getGeneration(),
                execution.getAttempt(),
                execution.getWorkerId(),
                execution.getStartedAt(),
                execution.getFinishedAt(),
                execution.getResult(),
                execution.getErrorClass(),
                execution.getError()
        );
    }
}
