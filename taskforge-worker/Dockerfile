# syntax=docker/dockerfile:1.7

FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /workspace

COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY taskforge-core/build.gradle.kts taskforge-core/build.gradle.kts
COPY taskforge-api/build.gradle.kts taskforge-api/build.gradle.kts
COPY taskforge-worker/build.gradle.kts taskforge-worker/build.gradle.kts
RUN chmod +x gradlew \
    && ./gradlew :taskforge-worker:dependencies --configuration runtimeClasspath --no-daemon

COPY taskforge-core/src taskforge-core/src
COPY taskforge-worker/src taskforge-worker/src
RUN ./gradlew :taskforge-worker:bootJar --no-daemon -x test \
    && set -e \
    && jar="$(find taskforge-worker/build/libs -maxdepth 1 -type f -name 'taskforge-worker-*.jar' ! -name '*-plain.jar' | head -n 1)" \
    && test -n "$jar" \
    && cp "$jar" /workspace/app.jar

FROM eclipse-temurin:21-jre-alpine AS runtime

ARG VERSION=0.1.0-SNAPSHOT
ARG VCS_REF=unknown
ARG SOURCE_URL=https://github.com/rohitaoswal/taskforge
LABEL org.opencontainers.image.title="TaskForge Worker" \
      org.opencontainers.image.description="TaskForge pull-based distributed job worker" \
      org.opencontainers.image.source="${SOURCE_URL}" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.version="${VERSION}"

RUN addgroup -S taskforge && adduser -S -G taskforge taskforge
WORKDIR /app
COPY --from=build --chown=taskforge:taskforge /workspace/app.jar /app/app.jar

USER taskforge
EXPOSE 8081
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=5 \
    CMD wget -q -O /dev/null http://127.0.0.1:8081/health || exit 1
STOPSIGNAL SIGTERM
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
