# Swagger / OpenAPI

The application uses `springdoc-openapi` 3.1.1 with Swagger UI.

## URLs

Replace `8080` if `SERVER_PORT` is different.

| Resource | URL |
|---|---|
| Swagger UI | http://localhost:8080/docs |
| Direct Swagger UI | http://localhost:8080/swagger-ui/index.html |
| OpenAPI JSON | http://localhost:8080/v3/api-docs |
| Health | http://localhost:8080/actuator/health |

The Docker Compose stack exposes the same port, so the URLs are unchanged:

```bash
docker compose up --build -d
open http://localhost:8080/docs
```

## Authentication in Swagger UI

If `SCHEDULER_API_KEY` is configured:

1. Open Swagger UI.
2. Click **Authorize**.
3. Enter the API key in `ApiKeyAuth` (`X-API-Key`).
4. Use **Try it out** on a job endpoint.

Swagger UI itself is not protected by the API key filter because the filter only applies to `/api/*`. Protect the docs and actuator endpoints with network policy or gateway authentication in production.

## Endpoint summary

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/v1/jobs` | Submit a job; supports `Idempotency-Key` and `X-Client-Id` |
| `GET` | `/api/v1/jobs/{jobId}` | Get current job state |
| `GET` | `/api/v1/jobs/{jobId}/executions` | Get execution history |
| `DELETE` | `/api/v1/jobs/{jobId}` | Cancel a job |
| `PATCH` | `/api/v1/jobs/{jobId}/schedule` | Reschedule a cancelled/dead job |
| `GET` | `/api/v1/dlq` | List dead-letter records |
| `POST` | `/api/v1/dlq/{recordId}/replay` | Replay a dead-letter record |
| `POST` | `/mock/webhook` | Local-only mock webhook when `local` profile is active |
| `GET` | `/mock/webhook/count` | Mock webhook call count |

## Job types

### `NOOP`

```json
{
  "type": "NOOP",
  "payload": {},
  "maxAttempts": 1
}
```

### `WEBHOOK`

```json
{
  "type": "WEBHOOK",
  "payload": {
    "url": "http://host.docker.internal:8080/mock/webhook",
    "method": "POST",
    "body": { "applicationId": "APP-10001" }
  },
  "maxAttempts": 3
}
```

`url` must be public unless `ALLOW_PRIVATE_NETWORKS=true` in the `local` profile. `method` is `GET`, `POST`, `PUT`, `PATCH`, or `DELETE`.

### `AI_PROMPT` / OpenAI

Enable the executor and configure an OpenAI-compatible endpoint:

```bash
export AI_ENABLED=true
export AI_API_KEY='sk-...'
export AI_BASE_URL='https://api.openai.com'
export AI_MODEL='gpt-4o-mini'
export AI_TIMEOUT_MS=30000
```

The executor calls `POST {AI_BASE_URL}/v1/chat/completions` with a bearer token and `Idempotency-Key: <jobId>:AI_PROMPT`.

```json
{
  "type": "AI_PROMPT",
  "payload": {
    "prompt": "Summarize this deployment checklist in five bullets.",
    "temperature": 0.2
  },
  "maxAttempts": 2
}
```

Current behavior: a successful OpenAI response completes the job; the response body is **not** persisted. Extend `AiPromptJobExecutor` if you need to store the model output.

## Raw OpenAPI JSON

```bash
curl -sS http://localhost:8080/v3/api-docs | python3 -m json.tool
```

## Generate a client or validate the spec

```bash
curl -sS http://localhost:8080/v3/api-docs -o openapi.json
npx @openapitools/openapi-generator-cli validate -i openapi.json
```

## Disable docs in production

Set these properties if the docs should not be exposed:

```yaml
springdoc:
  api-docs:
    enabled: false
  swagger-ui:
    enabled: false
```

## Troubleshooting

| Symptom | Check |
|---|---|
| `/docs` or `/swagger-ui/index.html` returns 404 | Confirm `springdoc-openapi-starter-webmvc-ui` is on the classpath and restart the app |
| `/v3/api-docs` returns 500 | Check application logs for controller/schema errors |
| `401` from a job request | Set `X-API-Key` via **Authorize** or remove `SCHEDULER_API_KEY` locally |
| Docs show no endpoints | Confirm the app scanned `com.example.scheduler` and check `springdoc` property overrides |
