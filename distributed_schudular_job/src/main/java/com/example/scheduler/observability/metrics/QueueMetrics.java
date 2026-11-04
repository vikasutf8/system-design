package com.example.scheduler.observability.metrics;

import com.example.scheduler.dispatch.redis.RedisKeys;
import com.example.scheduler.outbox.repository.OutboxDao;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

@Component
public class QueueMetrics {

    private static final Logger log = LoggerFactory.getLogger(QueueMetrics.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisKeys redisKeys;
    private final OutboxDao outboxDao;

    private final AtomicLong scheduledDepth = new AtomicLong();
    private final AtomicLong readyDepth = new AtomicLong();
    private final AtomicLong dlqDepth = new AtomicLong();
    private final AtomicLong outboxPending = new AtomicLong();

    public QueueMetrics(
            StringRedisTemplate redisTemplate,
            RedisKeys redisKeys,
            OutboxDao outboxDao,
            MeterRegistry meterRegistry
    ) {
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.outboxDao = outboxDao;

        Gauge.builder("scheduler.queue.depth", scheduledDepth, AtomicLong::doubleValue)
                .tag("queue", "scheduled")
                .register(meterRegistry);
        Gauge.builder("scheduler.queue.depth", readyDepth, AtomicLong::doubleValue)
                .tag("queue", "ready")
                .register(meterRegistry);
        Gauge.builder("scheduler.queue.depth", dlqDepth, AtomicLong::doubleValue)
                .tag("queue", "dlq")
                .register(meterRegistry);
        Gauge.builder("scheduler.outbox.pending", outboxPending, AtomicLong::doubleValue)
                .register(meterRegistry);
    }

    @Scheduled(fixedDelay = 15000)
    public void sample() {
        try {
            Long scheduled = redisTemplate.opsForZSet().zCard(redisKeys.scheduled());
            Long ready = redisTemplate.opsForStream().size(redisKeys.ready());
            Long dlq = redisTemplate.opsForStream().size(redisKeys.dlq());
            scheduledDepth.set(scheduled == null ? 0 : scheduled);
            readyDepth.set(ready == null ? 0 : ready);
            dlqDepth.set(dlq == null ? 0 : dlq);
            outboxPending.set(outboxDao.countPending());
        } catch (RuntimeException error) {
            log.warn("event=metrics.sample.failed errorClass={}", error.getClass().getSimpleName());
        }
    }
}
