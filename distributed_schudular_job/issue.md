# Issue Log

Append new issues with the next ID. Keep historical rows; do not renumber.

| ID | Issue | Evidence | Root cause | Fix / action | Status |
|----|-------|----------|------------|--------------|--------|
| #1 | Application fails to start while binding `spring.jackson.serialization` | `No enum constant tools.jackson.databind.SerializationFeature.write-dates-as-timestamps` during `JacksonProperties` binding | Spring Boot 4 uses Jackson 3. Date/time features such as `WRITE_DATES_AS_TIMESTAMPS` moved from `SerializationFeature` to `DateTimeFeature`. `spring.jackson.serialization.*` accepts only `SerializationFeature`. | Removed `spring.jackson.serialization.write-dates-as-timestamps: false` from `application.yml`. Jackson 3 writes ISO-8601 dates by default. Rebuild and restart. | Fixed |
| #2 | Netty macOS DNS native provider warning | `Can not find io.netty.resolver.dns.macos.MacOSDnsServerAddressStreamProvider` | The optional `netty-resolver-dns-native-macos` artifact is not on the classpath. Netty falls back to the system DNS resolver. | Non-blocking. Add `io.netty:netty-resolver-dns-native-macos` with the appropriate `osx-aarch_64`/`osx-x86_64` classifier only if macOS DNS behavior needs it. | Known warning |
| #3 | Hibernate reports no JTA platform | `HHH000489: No JTA platform available` | The application uses local Spring-managed JDBC/JPA transactions, not JTA/XA. | No action required for this deployment. Configure a JTA platform only if XA transactions are introduced. | Informational |

## Issue template

```markdown
| #N | Short title | Exact error/log line | Why it happened | What changed / next step | Fixed / Open / Known warning |
```
