package com.example.scheduler.recovery;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.dispatch.redis.RedisKeys;
import com.example.scheduler.dispatch.service.DispatchService;
import com.example.scheduler.job.repository.JobStateDao;
import com.example.scheduler.job.repository.RunningJob;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import com.example.scheduler.worker.service.WorkerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

@Service
public class PendingReclaimer {

    private static final Logger log = LoggerFactory.getLogger(PendingReclaimer.class);

    private final JobStateDao jobStateDao;
    private final DispatchService dispatchService;
    private final StringRedisTemplate redisTemplate;
    private final RedisKeys redisKeys;
    private final SchedulerProperties properties;
    private final SchedulerMetrics metrics;
    private final WorkerService workerService;
    private final Executor workerExecutor;

    public PendingReclaimer(
            JobStateDao jobStateDao,
            DispatchService dispatchService,
            StringRedisTemplate redisTemplate,
            RedisKeys redisKeys,
            SchedulerProperties properties,
            SchedulerMetrics metrics,
            WorkerService workerService,
            @Qualifier("workerExecutor") Executor workerExecutor
    ) {
        this.jobStateDao = jobStateDao;
        this.dispatchService = dispatchService;
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.properties = properties;
        this.metrics = metrics;
        this.workerService = workerService;
        this.workerExecutor = workerExecutor;
    }

    @Scheduled(fixedDelayString = "${scheduler.recovery.interval-ms:5000}")
    public void reclaim() {
        reclaimExpiredLeases();
        reclaimPendingMessages();
    }

    private void reclaimExpiredLeases() {
        List<RunningJob> expired = jobStateDao.findExpiredRunning(properties.recovery().batchSize());
        for (RunningJob job : expired) {
            if (job.attempts() >= job.maxAttempts()) {
                boolean updated = jobStateDao.markDead(
                        job.id(), job.generation(), "Worker lease expired after max attempts");
                if (updated) {
                    metrics.recordDead(job.type());
                    metrics.recordReclaimed("expired_lease_dead");
                    dispatchService.deadLetter(
                            job.id(), job.generation(), job.type(),
                            "LeaseExpired", "Worker lease expired after max attempts");
                }
                continue;
            }

            Instant nextAttemptAt = Instant.now();
            Optional<Long> nextGeneration = jobStateDao.markRetrying(
                    job.id(), job.generation(), nextAttemptAt, "Worker lease expired");
            if (nextGeneration.isPresent()) {
                dispatchService.schedule(job.id(), nextAttemptAt);
                metrics.recordReclaimed("expired_lease");
                log.warn("event=job.lease.reclaimed jobId={} type={} attempts={} generation={}",
                        job.id(), job.type(), job.attempts(), nextGeneration.get());
            } else {
                metrics.recordStale("lease_reclaim");
            }
        }
    }

    private void reclaimPendingMessages() {
        try {
            PendingMessages pending = redisTemplate.opsForStream().pending(
                    redisKeys.ready(), DispatchService.GROUP, Range.unbounded(),
                    properties.recovery().batchSize());

            long minIdleMs = Math.max(properties.worker().minIdleMs(), properties.worker().leaseMs());
            int claimedCount = 0;

            for (PendingMessage message : pending) {
                if (message.getElapsedTimeSinceLastDelivery().toMillis() < minIdleMs) {
                    continue;
                }
                List<MapRecord<String, Object, Object>> claimed = redisTemplate.opsForStream().claim(
                        redisKeys.ready(),
                        DispatchService.GROUP,
                        "reclaimer-" + UUID.randomUUID(),
                        Duration.ofMillis(minIdleMs),
                        message.getId());

                for (MapRecord<String, Object, Object> record : claimed) {
                    claimedCount++;
                    workerExecutor.execute(() -> workerService.process(record));
                }
            }

            if (claimedCount > 0) {
                metrics.recordReclaimed("pending_message");
                log.warn("event=stream.pending.reclaimed count={}", claimedCount);
            }
        } catch (RuntimeException error) {
            log.warn("event=stream.pending.reclaim.failed errorClass={}",
                    error.getClass().getSimpleName());
        }
    }

}
