package com.example.scheduler.dispatch.service;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.dispatch.config.LuaScripts;
import com.example.scheduler.dispatch.redis.RedisKeys;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class PromotionService {

    private static final Logger log = LoggerFactory.getLogger(PromotionService.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisKeys redisKeys;
    private final LuaScripts luaScripts;
    private final SchedulerProperties properties;
    private final LeaderElectionService leaderElectionService;
    private final SchedulerMetrics metrics;

    public PromotionService(
            StringRedisTemplate redisTemplate,
            RedisKeys redisKeys,
            LuaScripts luaScripts,
            SchedulerProperties properties,
            LeaderElectionService leaderElectionService,
            SchedulerMetrics metrics
    ) {
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.luaScripts = luaScripts;
        this.properties = properties;
        this.leaderElectionService = leaderElectionService;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${scheduler.promotion.interval-ms:1000}")
    public void promoteDueJobs() {
        if (!properties.promotion().enabled()) {
            return;
        }
        if (!leaderElectionService.isLeader()) {
            return;
        }
        String token = leaderElectionService.token();
        if (token == null) {
            return;
        }

        long nowMs = System.currentTimeMillis();
        try {
            List<?> result = redisTemplate.execute(
                    luaScripts.promote(),
                    List.of(redisKeys.scheduled(), redisKeys.ready(), redisKeys.leader()),
                    Long.toString(nowMs),
                    Integer.toString(properties.promotion().batchSize()),
                    token,
                    redisKeys.shard()
            );

            if (result == null || result.size() < 2) {
                log.warn("event=promotion.unexpected_result result={}", result);
                return;
            }

            long promoted = ((Number) result.get(0)).longValue();
            long maxLagMs = ((Number) result.get(1)).longValue();

            if (promoted == -1L) {
                leaderElectionService.markLost("promotion_fenced");
                return;
            }

            if (promoted > 0) {
                metrics.recordPromotion(redisKeys.shard(), (int) promoted, maxLagMs);
                log.info("event=promotion.completed promoted={} maxLagMs={} batchSize={}",
                        promoted, maxLagMs, properties.promotion().batchSize());
            } else {
                log.debug("event=promotion.empty nowMs={}", nowMs);
            }
        } catch (RuntimeException error) {
            metrics.recordRedisError("promote");
            log.error("event=promotion.failed errorClass={}", error.getClass().getSimpleName(), error);
        }
    }
}
