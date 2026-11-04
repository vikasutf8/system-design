package com.example.scheduler.worker.executor;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.common.exception.JobExecutionException;
import com.example.scheduler.worker.support.JobExecutionContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(prefix = "scheduler.ai", name = "enabled", havingValue = "true")
public class AiPromptJobExecutor implements JobExecutor {

    private static final Logger log = LoggerFactory.getLogger(AiPromptJobExecutor.class);

    private final SchedulerProperties.Ai ai;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public AiPromptJobExecutor(SchedulerProperties properties, ObjectMapper objectMapper) {
        this.ai = properties.ai();
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.worker().connectTimeoutMs()))
                .build();
    }

    @Override
    public String type() {
        return "AI_PROMPT";
    }

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        JsonNode payload = context.payload();
        String prompt = payload.path("prompt").asText(null);
        if (prompt == null || prompt.isBlank()) {
            throw new JobExecutionException("AI payload requires prompt", false, "MissingPrompt");
        }
        if (ai.apiKey() == null || ai.apiKey().isBlank()) {
            throw new JobExecutionException("AI API key is not configured", false, "MissingAiApiKey");
        }
        if (ai.model() == null || ai.model().isBlank()) {
            throw new JobExecutionException("AI model is not configured", false, "MissingAiModel");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", ai.model());
        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "user", "content", prompt));
        body.put("messages", messages);
        if (payload.has("temperature")) {
            body.put("temperature", payload.get("temperature").asDouble());
        }

        if (ai.baseUrl() == null || ai.baseUrl().isBlank()) {
            throw new JobExecutionException("AI base URL is not configured", false, "MissingAiBaseUrl");
        }
        String baseUrl = ai.baseUrl().endsWith("/")
                ? ai.baseUrl().substring(0, ai.baseUrl().length() - 1)
                : ai.baseUrl();

        URI endpoint;
        try {
            endpoint = URI.create(baseUrl + "/v1/chat/completions");
        } catch (IllegalArgumentException error) {
            throw new JobExecutionException("AI base URL is invalid", error, false, "InvalidAiBaseUrl");
        }

        try {
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofMillis(ai.timeoutMs()))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + ai.apiKey())
                    .header("Idempotency-Key", context.idempotencyKey())
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();

            long startedAt = System.nanoTime();
            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString());
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000;
            int status = response.statusCode();

            log.info("event=ai.completed jobId={} model={} promptLength={} status={} durationMs={}",
                    context.jobId(), ai.model(), prompt.length(), status, durationMs);

            if (status >= 200 && status < 300) {
                return;
            }
            boolean retryable = status == 408 || status == 425 || status == 429 || status >= 500;
            throw new JobExecutionException(
                    "AI provider returned HTTP " + status, retryable, "AiHttp" + status);
        } catch (HttpTimeoutException error) {
            throw new JobExecutionException("AI request timed out", error, true, "AiTimeout");
        } catch (IOException error) {
            throw new JobExecutionException("AI request failed", error, true, "AiIoError");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new JobExecutionException("AI request interrupted", error, true, "AiInterrupted");
        }
    }
}
