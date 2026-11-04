package com.example.scheduler.worker.support;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.common.exception.JobExecutionException;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrlGuardTest {

    @Test
    void rejectsNonHttpSchemes() {
        UrlGuard guard = new UrlGuard(properties(false));

        assertThatThrownBy(() -> guard.validate("file:///etc/passwd"))
                .isInstanceOf(JobExecutionException.class)
                .hasMessageContaining("http");
    }

    @Test
    void rejectsCredentialsInUrl() {
        UrlGuard guard = new UrlGuard(properties(false));

        assertThatThrownBy(() -> guard.validate("https://user:password@example.com/hook"))
                .isInstanceOf(JobExecutionException.class)
                .hasMessageContaining("credentials");
    }

    @Test
    void rejectsLoopbackWhenPrivateNetworksAreDisabled() {
        UrlGuard guard = new UrlGuard(properties(false));

        assertThatThrownBy(() -> guard.validate("http://127.0.0.1:8080/hook"))
                .isInstanceOf(JobExecutionException.class);
    }

    @Test
    void allowsLoopbackWhenPrivateNetworksAreEnabled() throws Exception {
        UrlGuard guard = new UrlGuard(properties(true));

        URI uri = guard.validate("http://127.0.0.1:8080/hook");

        assertThat(uri.getHost()).isEqualTo("127.0.0.1");
        assertThat(uri.getPath()).isEqualTo("/hook");
    }

    private SchedulerProperties properties(boolean allowPrivateNetworks) {
        return new SchedulerProperties(
                0,
                new SchedulerProperties.Worker(true, 1, 1, 100, 1_000, 1_000, 1_000, 1_000),
                new SchedulerProperties.Promotion(true, 1_000, 10),
                new SchedulerProperties.Leader(10_000, 3_000),
                new SchedulerProperties.Outbox(500, 10),
                new SchedulerProperties.Retry(1_000, 60_000, 0.2),
                new SchedulerProperties.Recovery(5_000, 30_000, 10),
                new SchedulerProperties.Cron(true, 1_000),
                new SchedulerProperties.Security("", allowPrivateNetworks),
                new SchedulerProperties.Ai(false, "http://localhost", "", "test", 1_000)
        );
    }
}
