package com.example.scheduler.observability.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class SchedulerMetrics {

    private final MeterRegistry registry;
    private final AtomicInteger leader = new AtomicInteger(0);
    private final AtomicInteger workerInFlight = new AtomicInteger(0);

    public SchedulerMetrics(MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder("scheduler.leader", leader, AtomicInteger::doubleValue).register(registry);
        Gauge.builder("scheduler.worker.in.flight", workerInFlight, AtomicInteger::doubleValue)
                .register(registry);
    }

    public void recordSubmitted(String type) {
        Counter.builder("scheduler.jobs.submitted")
                .tag("type", type)
                .register(registry)
                .increment();
    }

    public void recordSubmitDuration(String type, Duration duration) {
        Timer.builder("scheduler.job.submit.duration")
                .tag("type", type)
                .register(registry)
                .record(duration);
    }

    public void recordPromotion(String shard, int count, long maxLagMs) {
        Counter.builder("scheduler.jobs.promoted")
                .tag("shard", shard)
                .register(registry)
                .increment(count);
        Timer.builder("scheduler.schedule.lag")
                .tag("shard", shard)
                .register(registry)
                .record(Duration.ofMillis(Math.max(0, maxLagMs)));
    }

    public void recordExecution(String type, String outcome, long durationMs) {
        Counter.builder("scheduler.jobs." + outcome.toLowerCase())
                .tag("type", type)
                .register(registry)
                .increment();
        Timer.builder("scheduler.job.execution")
                .tag("type", type)
                .tag("outcome", outcome)
                .register(registry)
                .record(Duration.ofMillis(Math.max(0, durationMs)));
    }

    public void recordRetry(String type) {
        Counter.builder("scheduler.retries")
                .tag("type", type)
                .register(registry)
                .increment();
    }

    public void recordDead(String type) {
        Counter.builder("scheduler.jobs.dead")
                .tag("type", type)
                .register(registry)
                .increment();
    }

    public void recordReclaimed(String reason) {
        Counter.builder("scheduler.jobs.reclaimed")
                .tag("reason", reason)
                .register(registry)
                .increment();
    }

    public void recordStale(String transition) {
        Counter.builder("scheduler.jobs.stale.updates")
                .tag("transition", transition)
                .register(registry)
                .increment();
    }

    public void recordOutboxFailure(String errorClass) {
        Counter.builder("scheduler.outbox.relay.failures")
                .tag("error_class", errorClass)
                .register(registry)
                .increment();
    }

    public void recordRedisError(String operation) {
        Counter.builder("scheduler.redis.errors")
                .tag("operation", operation)
                .register(registry)
                .increment();
    }

    public void recordCronDuplicate() {
        Counter.builder("scheduler.cron.duplicates").register(registry).increment();
    }

    public void recordDlqReplay() {
        Counter.builder("scheduler.dlq.replayed").register(registry).increment();
    }

    public void setLeader(boolean isLeader) {
        leader.set(isLeader ? 1 : 0);
    }

    public void workerStarted() {
        workerInFlight.incrementAndGet();
    }

    public void workerFinished() {
        workerInFlight.updateAndGet(current -> Math.max(0, current - 1));
    }
}
