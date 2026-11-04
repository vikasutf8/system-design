FROM maven:3.9-eclipse-temurin-25 AS build

WORKDIR /workspace
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -q -DskipTests dependency:go-offline
COPY src src
RUN ./mvnw -q -DskipTests package

FROM eclipse-temurin:25-jdk AS runtime

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 scheduler

WORKDIR /app
COPY --from=build /workspace/target/distributed-job-scheduler-*.jar app.jar
RUN chown scheduler:scheduler app.jar

USER scheduler
EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=3s --start-period=45s --retries=20 \
    CMD curl -fsS http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
