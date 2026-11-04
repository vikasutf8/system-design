package com.example.scheduler.common.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

    @Bean
    OpenAPI schedulerOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("Distributed Job Scheduler API")
                        .version("v1")
                        .description("""
                                Submit and manage PostgreSQL-backed jobs, inspect executions,
                                and replay dead-letter records.

                                Supported job types:
                                - NOOP: validates the dispatch pipeline
                                - WEBHOOK: HTTP callback with SSRF protection
                                - AI_PROMPT: OpenAI-compatible `/v1/chat/completions`
                                """))
                .servers(List.of(new Server().url("/").description("Current server")))
                .components(new Components().addSecuritySchemes(
                        "ApiKeyAuth",
                        new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-API-Key")
                                .description("Required when SCHEDULER_API_KEY is configured")))
                .addSecurityItem(new SecurityRequirement().addList("ApiKeyAuth"));
    }
}
