package com.example.scheduler.worker.service;

import com.example.scheduler.common.config.SchedulerProperties;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class RetryPolicy {

    private final SchedulerProperties.Retry properties;

    public RetryPolicy(SchedulerProperties properties) {
        this.properties = properties.retry();
    }

    public Instant nextAttemptAt(int attempt, Instant now) {
        long exponential = Math.min(
                properties.capMs(),
                properties.baseMs() * (1L << Math.min(Math.max(0, attempt - 1), 20))
        );
        long jitter = (long) (exponential * properties.jitterRatio());
        long delay = exponential - jitter + ThreadLocalRandom.current().nextLong(jitter + 1);
        return now.plusMillis(Math.max(0, delay));
    }
}
