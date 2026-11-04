# Issue Log

Append new issues with the next ID. Keep historical rows; do not renumber.

| ID | Issue | Evidence | Root cause | Fix / action | Status |
|----|-------|----------|------------|--------------|--------|
| #1 | Application fails to start while binding `spring.jackson.serialization` | `No enum constant tools.jackson.databind.SerializationFeature.write-dates-as-timestamps` during `JacksonProperties` binding | Spring Boot 4 uses Jackson 3. Date/time features such as `WRITE_DATES_AS_TIMESTAMPS` moved from `SerializationFeature` to `DateTimeFeature`. `spring.jackson.serialization.*` accepts only `SerializationFeature`. | Removed `spring.jackson.serialization.write-dates-as-timestamps: false` from `application.yml`. Jackson 3 writes ISO-8601 dates by default. Rebuild and restart. | Fixed |
| #2 | Netty macOS DNS native provider warning | `Can not find io.netty.resolver.dns.macos.MacOSDnsServerAddressStreamProvider` | The optional `netty-resolver-dns-native-macos` artifact is not on the classpath. Netty falls back to the system DNS resolver. | Non-blocking. Add `io.netty:netty-resolver-dns-native-macos` with the appropriate `osx-aarch_64`/`osx-x86_64` classifier only if macOS DNS behavior needs it. | Known warning |
| #3 | Hibernate reports no JTA platform | `HHH000489: No JTA platform available` | The application uses local Spring-managed JDBC/JPA transactions, not JTA/XA. | No action required for this deployment. Configure a JTA platform only if XA transactions are introduced. | Informational |
| #4 | `/docs` and `/favicon.ico` returned 500 with `NoResourceFoundException` stack traces | `No static resource docs for request '/docs'` logged as `event=api.error status=500` | Swagger UI was configured at `/swagger-ui.html`, not `/docs`; the generic `Exception` handler also mapped missing static resources to 500. | Set `springdoc.swagger-ui.path=/docs` and added a `NoResourceFoundException` handler returning 404 without a stack trace. Use `/docs` after restart. | Fixed |
| #5 | Worker logs `QueryTimeoutException` during normal blocking stream reads | `WorkerLoop - event=worker.read.failed errorClass=QueryTimeoutException` | `spring.data.redis.timeout` was 2s, equal to `WORKER_BLOCK_MS=2000`; Lettuce timed out the blocking `XREAD` before Redis returned. | Increased default `REDIS_TIMEOUT` to 5s and documented `REDIS_TIMEOUT > WORKER_BLOCK_MS`; added both to Compose. | Fixed |
| #6 | Job submission fails with `InvalidDataAccessApiUsageException` when writing JSONB payload | `Could not deserialize string to java type: class tools.jackson.databind.JsonNode` | Hibernate 7.4 chooses its Jackson 2 `FormatMapper` when both Jackson 2 and Jackson 3 are on the classpath; Jackson 2 cannot deserialize the Jackson 3 `JsonNode` used by the entity. | Set `spring.jpa.properties.hibernate.type.json_format_mapper=jackson3` so Hibernate uses `Jackson3JsonFormatMapper`. Restart and resubmit. | Fixed |

## Issue template

```markdown
| #N | Short title | Exact error/log line | Why it happened | What changed / next step | Fixed / Open / Known warning |
```
