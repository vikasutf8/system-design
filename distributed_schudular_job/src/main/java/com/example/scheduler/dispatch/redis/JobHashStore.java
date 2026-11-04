package com.example.scheduler.dispatch.redis;

import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.repository.ClaimedJob;
import com.example.scheduler.job.repository.ScheduledJob;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
public class JobHashStore {

    private static final Logger log = LoggerFactory.getLogger(JobHashStore.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisKeys redisKeys;
    private final ObjectMapper objectMapper;

    public JobHashStore(
            StringRedisTemplate redisTemplate,
            RedisKeys redisKeys,
            ObjectMapper objectMapper
    ) {
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.objectMapper = objectMapper;
    }

    public void write(Job job) {
        String payload;
        try {
            payload = objectMapper.writeValueAsString(job.getPayload());
        } catch (JacksonException error) {
            throw new IllegalStateException("Cannot serialize job payload for " + job.getId(), error);
        }
        writeRaw(
                job.getId(),
                job.getType(),
                payload,
                job.getStatus().name(),
                job.getScheduledAt(),
                job.getAttempts(),
                job.getMaxAttempts(),
                job.getGeneration()
        );
    }

    public void write(ScheduledJob job, String status) {
        writeRaw(
                job.id(),
                job.type(),
                job.payload(),
                status,
                job.scheduledAt(),
                job.attempts(),
                job.maxAttempts(),
                job.generation()
        );
    }

    public void write(ClaimedJob job, String status) {
        writeRaw(
                job.id(),
                job.type(),
                job.payload(),
                status,
                job.scheduledAt(),
                job.attempts(),
                job.maxAttempts(),
                job.generation()
        );
    }

    public void writeRaw(
            UUID jobId,
            String type,
            String payload,
            String status,
            Instant scheduledAt,
            int attempts,
            int maxAttempts,
            long generation
    ) {
Map<String, String> values = new LinkedHashMap<>();
values.put("type", type);
values.put("payload", payload);
values.put("status", status);
values.put("scheduled_at", Long.toString(scheduledAt.toEpochMilli()));
values.put("attempts", Integer.toString(attempts));
values.put("max_attempts", Integer.toString(maxAttempts));
values.put("generation", Long.toString(generation));
values.put("updated_at", Long.toString(Instant.now().toEpochMilli()));
redisTemplate.opsForHash().putAll(redisKeys.job(jobId), values);
log.debug("event=redis.job_hash.write jobId={} status={} generation={}",
        jobId, status, generation);
    }
}
