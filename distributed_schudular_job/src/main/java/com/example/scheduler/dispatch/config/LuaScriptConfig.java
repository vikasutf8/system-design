package com.example.scheduler.dispatch.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

@Configuration
public class LuaScriptConfig {

    @Bean
    public LuaScripts luaScripts() {
        return new LuaScripts(
                script("lua/promote.lua", List.class),
                script("lua/renew.lua", Long.class),
                script("lua/release.lua", Long.class),
                script("lua/reschedule.lua", Long.class),
                script("lua/dlq.lua", Long.class)
        );
    }

    private <T> DefaultRedisScript<T> script(String location, Class<T> resultType) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(location));
        script.setResultType(resultType);
        return script;
    }
}
