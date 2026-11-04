package com.example.scheduler.job.dto;

public record DlqRecord(
        String jobId,
        String generation,
        String type,
        String errorClass,
        String error,
        String failedAt
) {
}
