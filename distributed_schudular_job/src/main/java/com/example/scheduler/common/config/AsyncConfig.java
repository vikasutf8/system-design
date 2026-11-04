package com.example.scheduler.common.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import com.example.scheduler.observability.logging.ObservabilityTaskDecorator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

@Configuration
@EnableAsync
public class AsyncConfig {

    @Bean("workerExecutor")
    public ThreadPoolTaskExecutor workerExecutor(
            SchedulerProperties properties,
            MeterRegistry meterRegistry,
            ObservabilityTaskDecorator taskDecorator
    ) {
        int concurrency = properties.worker().concurrency();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(concurrency);
        executor.setMaxPoolSize(concurrency);
        executor.setQueueCapacity(Math.max(8, concurrency * 2));
        executor.setThreadNamePrefix("scheduler-worker-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setTaskDecorator(taskDecorator);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        ExecutorServiceMetrics.monitor(
                meterRegistry, executor.getThreadPoolExecutor(), "scheduler.worker");
        return executor;
    }

    @Bean("apiExecutor")
    public ThreadPoolTaskExecutor apiExecutor(
            MeterRegistry meterRegistry,
            ObservabilityTaskDecorator taskDecorator
    ) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("scheduler-api-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setTaskDecorator(taskDecorator);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        executor.initialize();
        ExecutorServiceMetrics.monitor(
                meterRegistry, executor.getThreadPoolExecutor(), "scheduler.api");
        return executor;
    }
}
