package com.example.scheduler.worker.support;

import tools.jackson.databind.JsonNode;

import java.util.UUID;

public record JobExecutionContext(
        UUID jobId,
        String type,
        long generation,
        int attempt,
        JsonNode payload,
        String workerId
) {

    public String idempotencyKey() {
        return jobId + ":" + type;
    }
}
