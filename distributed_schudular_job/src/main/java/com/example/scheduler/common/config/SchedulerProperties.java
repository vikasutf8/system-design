package com.example.scheduler.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "scheduler")
public record SchedulerProperties(
        int shard,
        Worker worker,
        Promotion promotion,
        Leader leader,
        Outbox outbox,
        Retry retry,
        Recovery recovery,
        Cron cron,
        Security security,
        Ai ai
) {

    public record Worker(
            boolean enabled,
            int concurrency,
            int pollBatchSize,
            long blockMs,
            long leaseMs,
            long minIdleMs,
            long connectTimeoutMs,
            long readTimeoutMs
    ) {
    }

    public record Promotion(boolean enabled, long intervalMs, int batchSize) {
    }

    public record Leader(long ttlMs, long renewMs) {
    }

    public record Outbox(long relayIntervalMs, int batchSize) {
    }

    public record Retry(long baseMs, long capMs, double jitterRatio) {
    }

    public record Recovery(long intervalMs, long reconcileIntervalMs, int batchSize) {
    }

    public record Cron(boolean enabled, long intervalMs) {
    }

    public record Security(String apiKey, boolean allowPrivateNetworks) {
    }

    public record Ai(boolean enabled, String baseUrl, String apiKey, String model, long timeoutMs) {
    }
}
