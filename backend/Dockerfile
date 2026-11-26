# Core API image (12 section 4). Build context: backend/.
# Base images are overridable so CI/Dependabot can pin tag+digest; defaults are tags (digests are updated by Dependabot).
ARG JDK_IMAGE=eclipse-temurin:21-jdk
ARG JRE_IMAGE=eclipse-temurin:21-jre

# ---- build: wrapper + dependency layer cached before sources ----
FROM ${JDK_IMAGE} AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN chmod +x gradlew && ./gradlew --no-daemon dependencies > /dev/null 2>&1 || true
COPY src src
RUN ./gradlew --no-daemon bootJar -x test \
 && java -Djarmode=layertools -jar build/libs/app.jar extract --destination /layers

# ---- runtime: JRE only, non-root, layered ----
FROM ${JRE_IMAGE} AS runtime
ARG APP_VERSION=dev
LABEL org.opencontainers.image.title="spendguard-core-api" \
      org.opencontainers.image.version="${APP_VERSION}" \
      org.opencontainers.image.source="https://github.com/spendguard/spendguard"
RUN groupadd --system --gid 10001 spendguard && useradd --system --uid 10001 --gid 10001 --no-create-home spendguard
WORKDIR /app
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
USER 10001:10001
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75" APP_VERSION=${APP_VERSION}
EXPOSE 8081
# readiness on the internal management port (DB + Flyway done); no curl in the image, so a bash /dev/tcp probe
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=12 CMD \
  bash -c 'exec 3<>/dev/tcp/127.0.0.1/8082 && printf "GET /actuator/health/readiness HTTP/1.0\r\n\r\n" >&3 && grep -q "\"status\":\"UP\"" <&3'
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
