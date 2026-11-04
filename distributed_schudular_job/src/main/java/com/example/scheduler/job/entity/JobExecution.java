package com.example.scheduler.job.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "job_executions")
public class JobExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_id", nullable = false)
    private UUID jobId;

    @Column(nullable = false)
    private long generation;

    @Column(nullable = false)
    private int attempt;

    @Column(name = "worker_id", length = 128)
    private String workerId;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(length = 16)
    private String result;

    @Column(name = "error_class", length = 128)
    private String errorClass;

    @Column(columnDefinition = "text")
    private String error;

    protected JobExecution() {
    }

    public static JobExecution started(
            UUID jobId,
            long generation,
            int attempt,
            String workerId,
            Instant startedAt
    ) {
        JobExecution execution = new JobExecution();
        execution.jobId = jobId;
        execution.generation = generation;
        execution.attempt = attempt;
        execution.workerId = workerId;
        execution.startedAt = startedAt;
        return execution;
    }

    public void finish(String result, String errorClass, String error, Instant finishedAt) {
        this.result = result;
        this.errorClass = errorClass;
        this.error = error;
        this.finishedAt = finishedAt;
    }

    public Long getId() {
        return id;
    }

    public UUID getJobId() {
        return jobId;
    }

    public long getGeneration() {
        return generation;
    }

    public int getAttempt() {
        return attempt;
    }

    public String getWorkerId() {
        return workerId;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public String getResult() {
        return result;
    }

    public String getErrorClass() {
        return errorClass;
    }

    public String getError() {
        return error;
    }
}
