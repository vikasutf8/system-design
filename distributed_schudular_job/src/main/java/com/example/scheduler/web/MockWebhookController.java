package com.example.scheduler.web;

import tools.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
@RequestMapping("/mock/webhook")
@ConditionalOnProperty(prefix = "scheduler.mock", name = "webhook-enabled", havingValue = "true")
@Tag(name = "Mock Webhook", description = "Local development endpoint for WEBHOOK jobs")
public class MockWebhookController {

    private static final Logger log = LoggerFactory.getLogger(MockWebhookController.class);

    private final AtomicInteger calls = new AtomicInteger();

    @PostMapping
    @Operation(summary = "Receive a mock webhook",
            description = "Supports delayMs, fail, and failTimes controls for retry testing.")
    public Map<String, Object> receive(@RequestBody(required = false) JsonNode payload) {
        int call = calls.incrementAndGet();
        log.info("event=mock.webhook.received call={} payload={}", call, payload);

        long delayMs = payload == null ? 0 : payload.path("delayMs").asLong(0);
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }

        boolean fail = payload != null && payload.path("fail").asBoolean(false);
        int failTimes = payload == null ? 0 : payload.path("failTimes").asInt(0);
        if (fail || call <= failTimes) {
            throw new IllegalStateException("Simulated webhook failure at call " + call);
        }

        return Map.of("ok", true, "call", call);
    }

    @GetMapping("/count")
    @Operation(summary = "Get mock webhook call count")
    public Map<String, Object> count() {
        return Map.of("calls", calls.get());
    }
}
