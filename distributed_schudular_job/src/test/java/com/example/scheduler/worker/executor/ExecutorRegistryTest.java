package com.example.scheduler.worker.executor;

import com.example.scheduler.common.exception.JobExecutionException;
import com.example.scheduler.worker.support.JobExecutionContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutorRegistryTest {

    @Test
    void indexesExecutorsByType() {
        ExecutorRegistry registry = new ExecutorRegistry(List.of(executor("NOOP")));

        assertThat(registry.supports("NOOP")).isTrue();
        assertThat(registry.find("NOOP")).isPresent();
        assertThat(registry.types()).containsExactly("NOOP");
    }

    @Test
    void rejectsDuplicateExecutorTypes() {
        assertThatThrownBy(() -> new ExecutorRegistry(List.of(executor("NOOP"), executor("NOOP"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("NOOP");
    }

    @Test
    void returnsEmptyForUnknownType() {
        ExecutorRegistry registry = new ExecutorRegistry(List.of(executor("NOOP")));

        assertThat(registry.supports("WEBHOOK")).isFalse();
        assertThat(registry.find("WEBHOOK")).isEmpty();
    }

    private JobExecutor executor(String type) {
        return new JobExecutor() {
            @Override
            public String type() {
                return type;
            }

            @Override
            public void execute(JobExecutionContext context) throws JobExecutionException {
            }
        };
    }
}
