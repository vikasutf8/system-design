package com.example.scheduler.dispatch.service;

import com.example.scheduler.dispatch.config.LuaScripts;
import com.example.scheduler.dispatch.redis.JobHashStore;
import com.example.scheduler.dispatch.redis.RedisKeys;
import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.repository.ClaimedJob;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class DispatchService {

    public static final String GROUP = "workers";

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisKeys redisKeys;
    private final JobHashStore jobHashStore;
    private final LuaScripts luaScripts;
    private final SchedulerMetrics metrics;

    public DispatchService(
            StringRedisTemplate redisTemplate,
            RedisKeys redisKeys,
            JobHashStore jobHashStore,
            LuaScripts luaScripts,
            SchedulerMetrics metrics
    ) {
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.jobHashStore = jobHashStore;
        this.luaScripts = luaScripts;
        this.metrics = metrics;
    }

    public void schedule(UUID jobId, Instant scheduledAt) {
        redisTemplate.opsForZSet().add(
                redisKeys.scheduled(), jobId.toString(), scheduledAt.toEpochMilli());
        log.debug("event=redis.schedule jobId={} score={}", jobId, scheduledAt.toEpochMilli());
    }

    public void removeScheduled(UUID jobId) {
        redisTemplate.opsForZSet().remove(redisKeys.scheduled(), jobId.toString());
        log.debug("event=redis.unschedule jobId={}", jobId);
    }

    public void refreshHash(Job job) {
        jobHashStore.write(job);
    }

    public void updateHash(ClaimedJob job, String status) {
        try {
            jobHashStore.write(job, status);
            log.debug("event=redis.job_hash.updated jobId={} status={} generation={}",
                    job.id(), status, job.generation());
        } catch (RuntimeException error) {
            metrics.recordRedisError("hash");
            log.warn("event=redis.job_hash.update.failed jobId={} status={} errorClass={}",
                    job.id(), status, error.getClass().getSimpleName());
        }
    }

    public void ack(RecordId recordId) {
        try {
            redisTemplate.opsForStream().acknowledge(redisKeys.ready(), GROUP, recordId);
            log.debug("event=redis.ack recordId={}", recordId);
        } catch (RuntimeException error) {
            metrics.recordRedisError("ack");
            log.warn("event=redis.ack.failed recordId={} errorClass={}",
                    recordId, error.getClass().getSimpleName());
        }
    }

    public void rescheduleAndAck(
            UUID jobId,
            Instant nextAttemptAt,
            int attempts,
            long newGeneration,
            RecordId recordId
    ) {
        try {
            redisTemplate.execute(
                    luaScripts.reschedule(),
                    List.of(redisKeys.scheduled(), redisKeys.ready()),
                    jobId.toString(),
                    Long.toString(nextAttemptAt.toEpochMilli()),
                    Integer.toString(attempts),
                    Long.toString(newGeneration),
                    recordId.getValue(),
                    redisKeys.shard()
            );
            log.info("event=job.retry.scheduled jobId={} nextAttemptAt={} attempts={} generation={}",
                    jobId, nextAttemptAt, attempts, newGeneration);
        } catch (RuntimeException error) {
            metrics.recordRedisError("reschedule");
            log.error("event=job.retry.schedule.failed jobId={} errorClass={}",
                    jobId, error.getClass().getSimpleName(), error);
        }
    }

    public void deadLetterAndAck(
            UUID jobId,
            long generation,
            String type,
            String errorClass,
            String error,
            RecordId recordId
    ) {
        try {
            redisTemplate.execute(
                    luaScripts.dlq(),
                    List.of(redisKeys.ready(), redisKeys.dlq()),
                    jobId.toString(),
                    Long.toString(generation),
                    type,
                    errorClass,
                    error,
                    Long.toString(Instant.now().toEpochMilli()),
                    recordId.getValue()
            );
            log.warn("event=job.dead_lettered jobId={} generation={} errorClass={}",
                    jobId, generation, errorClass);
        } catch (RuntimeException redisError) {
            metrics.recordRedisError("dlq");
            log.error("event=job.dead_letter.failed jobId={} errorClass={}",
                    jobId, redisError.getClass().getSimpleName(), redisError);
        }
    }

    public void deadLetter(
            UUID jobId,
            long generation,
            String type,
            String errorClass,
            String error
    ) {
        try {
            redisTemplate.opsForStream().add(redisKeys.dlq(), java.util.Map.of(
                    "job_id", jobId.toString(),
                    "generation", Long.toString(generation),
                    "type", type,
                    "error_class", errorClass,
                    "error", error == null ? "" : error,
                    "failed_at", Long.toString(Instant.now().toEpochMilli())
            ));
            log.warn("event=job.dead_lettered_without_ack jobId={} generation={} errorClass={}",
                    jobId, generation, errorClass);
        } catch (RuntimeException redisError) {
            metrics.recordRedisError("dlq");
            log.error("event=job.dead_letter.failed jobId={} errorClass={}",
                    jobId, redisError.getClass().getSimpleName(), redisError);
        }
    }

    public void requeueAndAck(UUID jobId, long generation, String type, RecordId recordId) {
        try {
            redisTemplate.opsForStream().add(redisKeys.ready(), java.util.Map.of(
                    "job_id", jobId.toString(),
                    "generation", Long.toString(generation),
                    "type", type,
                    "enqueued_at", Long.toString(Instant.now().toEpochMilli())
            ));
            ack(recordId);
            log.warn("event=job.requeued_after_valid_lease jobId={} generation={}", jobId, generation);
        } catch (RuntimeException error) {
            metrics.recordRedisError("requeue");
            log.error("event=job.requeue.failed jobId={} errorClass={}",
                    jobId, error.getClass().getSimpleName(), error);
        }
    }
}
