package com.example.scheduler.worker.service;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.common.exception.JobExecutionException;
import com.example.scheduler.common.logging.JobLogContext;
import com.example.scheduler.dispatch.service.DispatchService;
import com.example.scheduler.job.entity.JobExecution;
import com.example.scheduler.job.repository.ClaimedJob;
import com.example.scheduler.job.repository.JobExecutionRepository;
import com.example.scheduler.job.repository.JobStateDao;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import com.example.scheduler.worker.executor.ExecutorRegistry;
import com.example.scheduler.worker.executor.JobExecutor;
import com.example.scheduler.worker.support.JobExecutionContext;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class WorkerService {

    private static final Logger log = LoggerFactory.getLogger(WorkerService.class);

    private final String workerId = "worker-" + UUID.randomUUID();

    private final JobStateDao jobStateDao;
    private final JobExecutionRepository jobExecutionRepository;
    private final ExecutorRegistry executorRegistry;
    private final RetryPolicy retryPolicy;
    private final DispatchService dispatchService;
    private final SchedulerMetrics metrics;
    private final SchedulerProperties properties;
    private final ObjectMapper objectMapper;

    public WorkerService(
            JobStateDao jobStateDao,
            JobExecutionRepository jobExecutionRepository,
            ExecutorRegistry executorRegistry,
            RetryPolicy retryPolicy,
            DispatchService dispatchService,
            SchedulerMetrics metrics,
            SchedulerProperties properties,
            ObjectMapper objectMapper
    ) {
        this.jobStateDao = jobStateDao;
        this.jobExecutionRepository = jobExecutionRepository;
        this.executorRegistry = executorRegistry;
        this.retryPolicy = retryPolicy;
        this.dispatchService = dispatchService;
        this.metrics = metrics;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public void process(MapRecord<String, Object, Object> record) {
        String rawJobId = field(record, "job_id");
        String rawGeneration = field(record, "generation");
        if (rawJobId == null || rawGeneration == null) {
            log.warn("event=worker.message.invalid recordId={} reason=missing_fields", record.getId());
            dispatchService.ack(record.getId());
            return;
        }

        UUID jobId;
        long generation;
        try {
            jobId = UUID.fromString(rawJobId);
            generation = Long.parseLong(rawGeneration);
        } catch (IllegalArgumentException error) {
            log.warn("event=worker.message.invalid recordId={} reason=parse_error", record.getId());
            dispatchService.ack(record.getId());
            return;
        }

        JobLogContext.setJob(jobId, field(record, "type"), generation, 0, workerId);
        metrics.workerStarted();
        try {
            claimAndExecute(record, jobId, generation);
        } catch (RuntimeException error) {
            log.error("event=worker.processing.failed jobId={} generation={} errorClass={}",
                    jobId, generation, error.getClass().getSimpleName(), error);
            // Do not acknowledge: the message stays pending and is recovered after the lease.
        } finally {
            metrics.workerFinished();
            JobLogContext.clear();
        }
    }

    private void claimAndExecute(MapRecord<String, Object, Object> record, UUID jobId, long generation) {
        Instant leaseUntil = Instant.now().plusMillis(properties.worker().leaseMs());
        Optional<ClaimedJob> claimed = jobStateDao.claim(jobId, generation, leaseUntil);
        if (claimed.isEmpty()) {
            log.info("event=worker.claim.stale jobId={} generation={}", jobId, generation);
            metrics.recordStale("claim");
            dispatchService.ack(record.getId());
            return;
        }

        ClaimedJob job = claimed.get();
        JobLogContext.setJob(jobId, job.type(), job.generation(), job.attempts(), workerId);
        log.info("event=worker.claim.succeeded jobId={} type={} attempt={} generation={}",
                jobId, job.type(), job.attempts(), job.generation());
        dispatchService.updateHash(job, "RUNNING");

        JsonNode payload;
        try {
            payload = objectMapper.readTree(job.payload());
        } catch (JacksonException error) {
            log.error("event=job.payload.invalid jobId={}", jobId, error);
            fail(record, job, new JobExecutionException(
                    "Stored payload is not valid JSON", false, "InvalidPayload"), Instant.now());
            return;
        }

        JobExecution execution = JobExecution.started(
                jobId, job.generation(), job.attempts(), workerId, Instant.now());
        saveExecution(execution);

        Optional<JobExecutor> executor = executorRegistry.find(job.type());
        if (executor.isEmpty()) {
            JobExecutionException error = new JobExecutionException(
                    "No executor registered for type " + job.type(), false, "UnsupportedJobType");
            finishExecution(execution, "DEAD", error.errorClass(), error.getMessage());
            fail(record, job, error, Instant.now());
            return;
        }

        long startedAt = System.nanoTime();
        try {
            executor.get().execute(new JobExecutionContext(
                    jobId, job.type(), job.generation(), job.attempts(), payload, workerId));
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000;

            boolean updated = jobStateDao.markSucceeded(jobId, job.generation());
            finishExecution(execution, "SUCCEEDED", null, null);
            if (updated) {
                dispatchService.updateHash(job, "SUCCEEDED");
                metrics.recordExecution(job.type(), "SUCCEEDED", durationMs);
                log.info("event=job.succeeded jobId={} type={} attempt={} durationMs={}",
                        jobId, job.type(), job.attempts(), durationMs);
            } else {
                metrics.recordStale("success");
                log.warn("event=job.success.stale jobId={} generation={}", jobId, job.generation());
            }
            dispatchService.ack(record.getId());
        } catch (JobExecutionException error) {
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000;
            metrics.recordExecution(job.type(), "FAILED", durationMs);
            log.warn("event=job.failed jobId={} type={} attempt={} retryable={} errorClass={} durationMs={}",
                    jobId, job.type(), job.attempts(), error.retryable(),
                    error.errorClass(), durationMs);
            finishExecution(execution, "FAILED", error.errorClass(), error.getMessage());
            fail(record, job, error, Instant.now());
        } catch (RuntimeException error) {
            metrics.recordExecution(job.type(), "FAILED", (System.nanoTime() - startedAt) / 1_000_000);
            log.error("event=job.failed.unexpected jobId={} type={} errorClass={}",
                    jobId, job.type(), error.getClass().getSimpleName(), error);
            finishExecution(execution, "FAILED", error.getClass().getSimpleName(), error.getMessage());
            // Leave the message unacknowledged; lease recovery will retry it.
        }
    }

    private void fail(
            MapRecord<String, Object, Object> record,
            ClaimedJob job,
            JobExecutionException error,
            Instant now
    ) {
        boolean exhausted = job.attempts() >= job.maxAttempts();
        if (!error.retryable() || exhausted) {
            boolean updated = jobStateDao.markDead(job.id(), job.generation(), error.getMessage());
            if (updated) {
                dispatchService.updateHash(job, "DEAD");
                metrics.recordDead(job.type());
                dispatchService.deadLetterAndAck(
                        job.id(), job.generation(), job.type(),
                        error.errorClass(), error.getMessage(), record.getId());
            } else {
                metrics.recordStale("dead");
                log.warn("event=job.dead.stale jobId={} generation={}", job.id(), job.generation());
                dispatchService.ack(record.getId());
            }
            return;
        }

        Instant nextAttemptAt = retryPolicy.nextAttemptAt(job.attempts(), now);
        Optional<Long> nextGeneration = jobStateDao.markRetrying(
                job.id(), job.generation(), nextAttemptAt, error.getMessage());
        if (nextGeneration.isEmpty()) {
            metrics.recordStale("retry");
            log.warn("event=job.retry.stale jobId={} generation={}", job.id(), job.generation());
            dispatchService.ack(record.getId());
            return;
        }

        metrics.recordRetry(job.type());
        dispatchService.rescheduleAndAck(
                job.id(),
                nextAttemptAt,
                job.attempts(),
                nextGeneration.get(),
                record.getId()
        );
    }

    private void saveExecution(JobExecution execution) {
        try {
            jobExecutionRepository.save(execution);
        } catch (RuntimeException error) {
            log.warn("event=job.execution.persist.failed jobId={} errorClass={}",
                    execution.getJobId(), error.getClass().getSimpleName());
        }
    }

    private void finishExecution(JobExecution execution, String result, String errorClass, String error) {
        execution.finish(result, errorClass, error, Instant.now());
        saveExecution(execution);
    }

    private String field(MapRecord<String, Object, Object> record, String name) {
        Object value = record.getValue().get(name);
        return value == null ? null : value.toString();
    }
}
