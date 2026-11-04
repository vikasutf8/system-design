package com.example.scheduler.job.service;

import com.example.scheduler.job.dto.JobRequest;
import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.repository.JobRepository;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import com.example.scheduler.outbox.entity.OutboxEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class JobSubmissionService {

    private static final Logger log = LoggerFactory.getLogger(JobSubmissionService.class);
    private static final int MAX_PAYLOAD_BYTES = 64 * 1024;
    private static final int DEFAULT_MAX_ATTEMPTS = 5;

    private final JobRepository jobRepository;
    private final JobWriteService jobWriteService;
    private final JobTypeCatalog jobTypeCatalog;
    private final SchedulerMetrics metrics;

    public JobSubmissionService(
            JobRepository jobRepository,
            JobWriteService jobWriteService,
            JobTypeCatalog jobTypeCatalog,
            SchedulerMetrics metrics
    ) {
        this.jobRepository = jobRepository;
        this.jobWriteService = jobWriteService;
        this.jobTypeCatalog = jobTypeCatalog;
        this.metrics = metrics;
    }

    public SubmissionResult submit(String rawClientId, String idempotencyKey, JobRequest request) {
        long startedAt = System.nanoTime();
        String clientId = normalizeClientId(rawClientId);
        validateRequest(request);

        String normalizedKey = normalizeKey(idempotencyKey);
        if (normalizedKey != null) {
            Optional<Job> existing = jobRepository.findByClientIdAndIdempotencyKey(clientId, normalizedKey);
            if (existing.isPresent()) {
                metrics.recordSubmitted(existing.get().getType());
                log.info("event=job.submit.idempotent_replay jobId={} clientId={} type={}",
                        existing.get().getId(), clientId, existing.get().getType());
                return new SubmissionResult(existing.get(), true);
            }
        }

        Instant now = Instant.now();
        Instant scheduledAt = request.scheduledAt() == null ? now : request.scheduledAt();
        int maxAttempts = request.maxAttempts() == null ? DEFAULT_MAX_ATTEMPTS : request.maxAttempts();
        UUID jobId = UUID.randomUUID();

        Job job = Job.newJob(
                jobId,
                clientId,
                request.type(),
                request.payload(),
                scheduledAt,
                maxAttempts,
                normalizedKey,
                now
        );

        try {
            jobWriteService.create(job, OutboxEntry.pending(jobId, job.getGeneration(), now));
        } catch (DataIntegrityViolationException conflict) {
            if (normalizedKey != null) {
                Optional<Job> existing = jobRepository.findByClientIdAndIdempotencyKey(clientId, normalizedKey);
                if (existing.isPresent()) {
                    metrics.recordSubmitted(existing.get().getType());
                    log.info("event=job.submit.idempotent_conflict jobId={} clientId={}",
                            existing.get().getId(), clientId);
                    return new SubmissionResult(existing.get(), true);
                }
            }
            throw conflict;
        }

        metrics.recordSubmitted(job.getType());
        metrics.recordSubmitDuration(job.getType(), Duration.ofNanos(System.nanoTime() - startedAt));
        log.info("event=job.submitted jobId={} clientId={} type={} scheduledAt={} maxAttempts={}",
                job.getId(), clientId, job.getType(), job.getScheduledAt(), job.getMaxAttempts());
        return new SubmissionResult(job, false);
    }

    private void validateRequest(JobRequest request) {
        if (!jobTypeCatalog.supports(request.type())) {
            throw new IllegalArgumentException("Unsupported job type: " + request.type());
        }
        int payloadBytes = request.payload().toString().getBytes(StandardCharsets.UTF_8).length;
        if (payloadBytes > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("payload exceeds " + MAX_PAYLOAD_BYTES + " bytes");
        }
    }

    private String normalizeClientId(String clientId) {
        if (clientId == null || clientId.isBlank()) {
            return "anonymous";
        }
        String normalized = clientId.trim();
        if (normalized.length() > 64) {
            throw new IllegalArgumentException("X-Client-Id must be at most 64 characters");
        }
        return normalized;
    }

    private String normalizeKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String normalized = idempotencyKey.trim();
        if (normalized.length() > 128) {
            throw new IllegalArgumentException("Idempotency-Key must be at most 128 characters");
        }
        return normalized;
    }

    public record SubmissionResult(Job job, boolean replay) {
    }
}
