package com.example.scheduler.dispatch.config;

import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

public record LuaScripts(
        DefaultRedisScript<List> promote,
        DefaultRedisScript<Long> renew,
        DefaultRedisScript<Long> release,
        DefaultRedisScript<Long> reschedule,
        DefaultRedisScript<Long> dlq
) {
}
