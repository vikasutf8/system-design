package com.example.scheduler.dispatch.service;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.dispatch.config.LuaScripts;
import com.example.scheduler.dispatch.redis.RedisKeys;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class LeaderElectionService {

    private static final Logger log = LoggerFactory.getLogger(LeaderElectionService.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisKeys redisKeys;
    private final LuaScripts luaScripts;
    private final SchedulerProperties properties;
    private final SchedulerMetrics metrics;
    private final String nodeId = "scheduler-" + UUID.randomUUID();

    private volatile String token;
    private volatile boolean leader;
    private volatile Instant leaseExpiresAt = Instant.EPOCH;

    public LeaderElectionService(
            StringRedisTemplate redisTemplate,
            RedisKeys redisKeys,
            LuaScripts luaScripts,
            SchedulerProperties properties,
            SchedulerMetrics metrics
    ) {
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.luaScripts = luaScripts;
        this.properties = properties;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${scheduler.leader.renew-ms:3000}")
    public void tick() {
        try {
            if (token == null) {
                acquire();
            } else {
                renew();
            }
        } catch (RuntimeException error) {
            log.debug("event=leader.tick.failed errorClass={}", error.getClass().getSimpleName());
        }
    }

    private void acquire() {
        Long epoch = redisTemplate.opsForValue().increment(redisKeys.leaderEpoch());
        String candidate = nodeId + ":" + (epoch == null ? 0 : epoch);
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                redisKeys.leader(),
                candidate,
                Duration.ofMillis(properties.leader().ttlMs())
        );
        if (Boolean.TRUE.equals(acquired)) {
            token = candidate;
            leader = true;
            leaseExpiresAt = Instant.now().plusMillis(properties.leader().ttlMs());
            metrics.setLeader(true);
            log.info("event=leader.acquired nodeId={} epoch={} ttlMs={}",
                    nodeId, epoch, properties.leader().ttlMs());
        } else {
            log.debug("event=leader.acquire.skipped nodeId={}", nodeId);
        }
    }

    private void renew() {
        Long renewed = redisTemplate.execute(
                luaScripts.renew(),
                List.of(redisKeys.leader()),
                token,
                Long.toString(properties.leader().ttlMs())
        );
        if (renewed != null && renewed == 1L) {
            leaseExpiresAt = Instant.now().plusMillis(properties.leader().ttlMs());
            log.debug("event=leader.renewed nodeId={} leaseExpiresAt={}", nodeId, leaseExpiresAt);
        } else {
            markLost("renew_rejected");
        }
    }

    public void markLost(String reason) {
        if (leader) {
            log.warn("event=leader.lost nodeId={} reason={}", nodeId, reason);
        }
        leader = false;
        token = null;
        leaseExpiresAt = Instant.EPOCH;
        metrics.setLeader(false);
    }

    public boolean isLeader() {
        return leader && Instant.now().isBefore(leaseExpiresAt);
    }

    public String token() {
        return token;
    }

    @PreDestroy
    public void release() {
        if (token == null) {
            return;
        }
        try {
            redisTemplate.execute(
                    luaScripts.release(),
                    List.of(redisKeys.leader()),
                    token
            );
            log.info("event=leader.released nodeId={}", nodeId);
        } catch (RuntimeException error) {
            log.warn("event=leader.release.failed nodeId={} errorClass={}",
                    nodeId, error.getClass().getSimpleName());
        } finally {
            leader = false;
            token = null;
            metrics.setLeader(false);
        }
    }
}
