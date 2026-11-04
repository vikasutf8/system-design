package com.example.scheduler.dispatch.redis;

import com.example.scheduler.common.config.SchedulerProperties;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class RedisKeys {

    private final int shard;

    public RedisKeys(SchedulerProperties properties) {
        this.shard = properties.shard();
    }

    public String scheduled() {
        return "scheduled:{" + shard + "}";
    }

    public String ready() {
        return "ready:{" + shard + "}";
    }

    public String dlq() {
        return "dlq:{" + shard + "}";
    }

    public String job(UUID jobId) {
        return "job:{" + shard + "}:" + jobId;
    }

    public String leader() {
        return "scheduler:leader:{" + shard + "}";
    }

    public String leaderEpoch() {
        return "scheduler:leader:epoch:{" + shard + "}";
    }

    public String shard() {
        return Integer.toString(shard);
    }
}
