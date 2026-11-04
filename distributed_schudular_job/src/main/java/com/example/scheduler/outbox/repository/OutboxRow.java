package com.example.scheduler.outbox.repository;

import java.util.UUID;

public record OutboxRow(Long id, UUID jobId, long generation) {
}
