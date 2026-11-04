package com.example.scheduler.worker.service;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.dispatch.redis.RedisKeys;
import com.example.scheduler.dispatch.service.DispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class WorkerLoop implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerLoop.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisKeys redisKeys;
    private final SchedulerProperties properties;
    private final WorkerService workerService;
    private final Executor workerExecutor;
    private final String consumerName = "consumer-" + UUID.randomUUID();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread readerThread;

    public WorkerLoop(
            StringRedisTemplate redisTemplate,
            RedisKeys redisKeys,
            SchedulerProperties properties,
            WorkerService workerService,
            @Qualifier("workerExecutor") Executor workerExecutor
    ) {
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.properties = properties;
        this.workerService = workerService;
        this.workerExecutor = workerExecutor;
    }

    @Override
    public void start() {
        if (!properties.worker().enabled()) {
            log.info("event=worker.loop.disabled");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            ensureConsumerGroup();
        } catch (RuntimeException error) {
            log.warn("event=worker.group.create.failed errorClass={}",
                    error.getClass().getSimpleName());
        }
        readerThread = Thread.ofPlatform()
                .name("scheduler-stream-reader")
                .daemon(true)
                .start(this::readLoop);
        log.info("event=worker.loop.started consumerName={} concurrency={} readyKey={}",
                consumerName, properties.worker().concurrency(), redisKeys.ready());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        Thread thread = readerThread;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
        log.info("event=worker.loop.stopped consumerName={}", consumerName);
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void readLoop() {
        while (running.get()) {
            try {
                List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                        Consumer.from(DispatchService.GROUP, consumerName),
                        StreamReadOptions.empty()
                                .count(properties.worker().pollBatchSize())
                                .block(Duration.ofMillis(properties.worker().blockMs())),
                        StreamOffset.create(redisKeys.ready(), ReadOffset.lastConsumed())
                );

                if (records == null || records.isEmpty()) {
                    continue;
                }

                log.debug("event=worker.read.batch size={}", records.size());
                for (MapRecord<String, Object, Object> record : records) {
                    workerExecutor.execute(() -> workerService.process(record));
                }
            } catch (RuntimeException error) {
                if (!running.get()) {
                    break;
                }
                log.warn("event=worker.read.failed errorClass={}", error.getClass().getSimpleName());
                String message = error.getMessage();
                if (message != null && message.contains("NOGROUP")) {
                    try {
                        ensureConsumerGroup();
                    } catch (RuntimeException groupError) {
                        log.warn("event=worker.group.recreate.failed errorClass={}",
                                groupError.getClass().getSimpleName());
                    }
                }
                sleepQuietly();
            }
        }
    }

    private void ensureConsumerGroup() {
        try {
            redisTemplate.execute((RedisCallback<String>) connection -> connection.streamCommands()
                    .xGroupCreate(
                            redisKeys.ready().getBytes(StandardCharsets.UTF_8),
                            DispatchService.GROUP,
                            ReadOffset.from("0"),
                            true));
            log.info("event=worker.group.created group={} stream={}",
                    DispatchService.GROUP, redisKeys.ready());
        } catch (RuntimeException error) {
            String message = error.getMessage();
            if (message != null && message.contains("BUSYGROUP")) {
                log.info("event=worker.group.exists group={} stream={}",
                        DispatchService.GROUP, redisKeys.ready());
                return;
            }
            throw error;
        }
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            running.set(false);
        }
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
