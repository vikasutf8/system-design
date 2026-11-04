package com.example.scheduler.job.entity;

import tools.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "jobs")
public class Job {

    @Id
    private UUID id;

    @Column(name = "client_id", nullable = false, length = 64)
    private String clientId;

    @Column(nullable = false, length = 64)
    private String type;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private JsonNode payload;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private JobStatus status;

    @Column(name = "scheduled_at", nullable = false)
    private Instant scheduledAt;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts;

    @Column(nullable = false)
    private long generation;

    @Column(name = "last_error", columnDefinition = "text")
    private String lastError;

    @Column(name = "cron_id")
    private UUID cronId;

    @Column(name = "fire_time")
    private Instant fireTime;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Job() {
    }

    public static Job newJob(
            UUID id,
            String clientId,
            String type,
            JsonNode payload,
            Instant scheduledAt,
            int maxAttempts,
            String idempotencyKey,
            Instant now
    ) {
        Job job = new Job();
        job.id = id;
        job.clientId = clientId;
        job.type = type;
        job.payload = payload;
        job.status = JobStatus.SCHEDULED;
        job.scheduledAt = scheduledAt;
        job.attempts = 0;
        job.maxAttempts = maxAttempts;
        job.generation = 1L;
        job.idempotencyKey = idempotencyKey;
        job.createdAt = now;
        job.updatedAt = now;
        return job;
    }

    public static Job newCronJob(
            UUID id,
            String clientId,
            String type,
            JsonNode payload,
            UUID cronId,
            Instant fireTime,
            int maxAttempts,
            Instant now
    ) {
        Job job = newJob(id, clientId, type, payload, now, maxAttempts, null, now);
        job.cronId = cronId;
        job.fireTime = fireTime;
        return job;
    }

    public UUID getId() {
        return id;
    }

    public String getClientId() {
        return clientId;
    }

    public String getType() {
        return type;
    }

    public JsonNode getPayload() {
        return payload;
    }

    public JobStatus getStatus() {
        return status;
    }

    public Instant getScheduledAt() {
        return scheduledAt;
    }

    public int getAttempts() {
        return attempts;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public long getGeneration() {
        return generation;
    }

    public String getLastError() {
        return lastError;
    }

    public UUID getCronId() {
        return cronId;
    }

    public Instant getFireTime() {
        return fireTime;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setStatus(JobStatus status) {
        this.status = status;
    }

    public void setScheduledAt(Instant scheduledAt) {
        this.scheduledAt = scheduledAt;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public void setGeneration(long generation) {
        this.generation = generation;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
    }

    public void setLockedUntil(Instant lockedUntil) {
        this.lockedUntil = lockedUntil;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
