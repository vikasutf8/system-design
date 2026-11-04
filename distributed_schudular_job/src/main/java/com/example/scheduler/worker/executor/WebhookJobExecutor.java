package com.example.scheduler.worker.executor;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.common.exception.JobExecutionException;
import com.example.scheduler.worker.support.JobExecutionContext;
import com.example.scheduler.worker.support.UrlGuard;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

@Component
public class WebhookJobExecutor implements JobExecutor {

    private static final Logger log = LoggerFactory.getLogger(WebhookJobExecutor.class);

    private final SchedulerProperties properties;
    private final UrlGuard urlGuard;
    private final HttpClient httpClient;

    public WebhookJobExecutor(SchedulerProperties properties, UrlGuard urlGuard) {
        this.properties = properties;
        this.urlGuard = urlGuard;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.worker().connectTimeoutMs()))
                .build();
    }

    @Override
    public String type() {
        return "WEBHOOK";
    }

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        JsonNode payload = context.payload();
        String rawUrl = payload.path("url").asText(null);
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new JobExecutionException("Webhook payload requires url", false, "MissingWebhookUrl");
        }

        URI uri = urlGuard.validate(rawUrl);
        String method = payload.path("method").asText("POST").toUpperCase(Locale.ROOT);
        if (method.isBlank()) {
            throw new JobExecutionException("Webhook method must not be blank", false, "MissingHttpMethod");
        }

        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(properties.worker().readTimeoutMs()))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", context.idempotencyKey());

        JsonNode headers = payload.get("headers");
        if (headers != null && headers.isObject()) {
            for (Map.Entry<String, JsonNode> header : headers.properties()) {
                if (header.getValue().isTextual()) {
                    requestBuilder.header(header.getKey(), header.getValue().asText());
                }
            }
        }

        JsonNode body = payload.get("body");
        try {
            if (body == null || body.isNull()) {
                requestBuilder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                requestBuilder.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
            }
        } catch (IllegalArgumentException error) {
            throw new JobExecutionException(
                    "Invalid HTTP method: " + method, error, false, "InvalidHttpMethod");
        }

        long startedAt = System.nanoTime();
        try {
            HttpResponse<String> response = httpClient.send(
                    requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000;
            int status = response.statusCode();
            log.info("event=webhook.completed jobId={} host={} method={} status={} durationMs={}",
                    context.jobId(), uri.getHost(), method, status, durationMs);

            if (status >= 200 && status < 300) {
                return;
            }

            boolean retryable = status == 408 || status == 425 || status == 429 || status >= 500;
            throw new JobExecutionException(
                    "Webhook returned HTTP " + status, retryable, "Http" + status);
        } catch (HttpTimeoutException error) {
            throw new JobExecutionException(
                    "Webhook timed out", error, true, "HttpTimeout");
        } catch (IOException error) {
            throw new JobExecutionException(
                    "Webhook I/O failure", error, true, "HttpIoError");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new JobExecutionException(
                    "Webhook interrupted", error, true, "HttpInterrupted");
        }
    }
}
