package com.example.scheduler.worker.service;

import com.example.scheduler.common.config.SchedulerProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class RetryPolicyTest {

    @Test
    void usesBaseDelayForFirstAttemptWhenJitterIsDisabled() {
        RetryPolicy policy = new RetryPolicy(properties(1_000, 60_000, 0.0));
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        Instant next = policy.nextAttemptAt(1, now);

        assertThat(Duration.between(now, next)).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void doublesDelayForEachAttempt() {
        RetryPolicy policy = new RetryPolicy(properties(1_000, 60_000, 0.0));
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        assertThat(Duration.between(now, policy.nextAttemptAt(2, now))).isEqualTo(Duration.ofSeconds(2));
        assertThat(Duration.between(now, policy.nextAttemptAt(3, now))).isEqualTo(Duration.ofSeconds(4));
        assertThat(Duration.between(now, policy.nextAttemptAt(4, now))).isEqualTo(Duration.ofSeconds(8));
    }

    @Test
    void capsTheDelay() {
        RetryPolicy policy = new RetryPolicy(properties(1_000, 5_000, 0.0));
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        assertThat(Duration.between(now, policy.nextAttemptAt(10, now))).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void jitterStaysWithinConfiguredBounds() {
        RetryPolicy policy = new RetryPolicy(properties(1_000, 60_000, 0.5));
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        for (int attempt = 1; attempt <= 10; attempt++) {
            long delayMs = Duration.between(now, policy.nextAttemptAt(attempt, now)).toMillis();
            long expected = Math.min(60_000, 1_000L << Math.min(attempt - 1, 20));
            assertThat(delayMs).isBetween(expected / 2, expected);
        }
    }

    private SchedulerProperties properties(long baseMs, long capMs, double jitterRatio) {
        return new SchedulerProperties(
                0,
                new SchedulerProperties.Worker(true, 1, 1, 100, 1_000, 1_000, 1_000, 1_000),
                new SchedulerProperties.Promotion(true, 1_000, 10),
                new SchedulerProperties.Leader(10_000, 3_000),
                new SchedulerProperties.Outbox(500, 10),
                new SchedulerProperties.Retry(baseMs, capMs, jitterRatio),
                new SchedulerProperties.Recovery(5_000, 30_000, 10),
                new SchedulerProperties.Cron(true, 1_000),
                new SchedulerProperties.Security("", false),
                new SchedulerProperties.Ai(false, "http://localhost", "", "test", 1_000)
        );
    }
}
