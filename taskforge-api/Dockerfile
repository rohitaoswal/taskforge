# syntax=docker/dockerfile:1.7

FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /workspace

COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY taskforge-core/build.gradle.kts taskforge-core/build.gradle.kts
COPY taskforge-api/build.gradle.kts taskforge-api/build.gradle.kts
COPY taskforge-worker/build.gradle.kts taskforge-worker/build.gradle.kts
RUN chmod +x gradlew \
    && ./gradlew :taskforge-api:dependencies --configuration runtimeClasspath --no-daemon

COPY taskforge-core/src taskforge-core/src
COPY taskforge-api/src taskforge-api/src
RUN ./gradlew :taskforge-api:bootJar --no-daemon -x test \
    && set -e \
    && jar="$(find taskforge-api/build/libs -maxdepth 1 -type f -name 'taskforge-api-*.jar' ! -name '*-plain.jar' | head -n 1)" \
    && test -n "$jar" \
    && cp "$jar" /workspace/app.jar

FROM eclipse-temurin:21-jre-alpine AS runtime

ARG VERSION=0.1.0-SNAPSHOT
ARG VCS_REF=unknown
ARG SOURCE_URL=https://github.com/rohitaoswal/taskforge
LABEL org.opencontainers.image.title="TaskForge API" \
      org.opencontainers.image.description="TaskForge job scheduling and history API" \
      org.opencontainers.image.source="${SOURCE_URL}" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.version="${VERSION}"

RUN addgroup -S taskforge && adduser -S -G taskforge taskforge
WORKDIR /app
COPY --from=build --chown=taskforge:taskforge /workspace/app.jar /app/app.jar

USER taskforge
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=5 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/api/health || exit 1
STOPSIGNAL SIGTERM
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
