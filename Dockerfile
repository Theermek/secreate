# Оба Java-сервиса собираются одним этапом, образ выбирается через target.
# Пустой этап. CI подменяет его своим кэшем зависимостей (ops/compose.seed.yaml).
FROM scratch AS maven-seed

# Maven уже в образе: сборке не нужно его скачивать. Версия та же, что в mvnw.
FROM maven:3.10.2-eclipse-temurin-25-alpine AS build
WORKDIR /src
COPY pom.xml ./
COPY .mvn .mvn
COPY contract/pom.xml contract/
COPY app/pom.xml app/
COPY emulator/pom.xml emulator/
COPY contract/src contract/src
COPY app/src app/src
COPY emulator/src emulator/src
# Кэш общий для всех рабочих копий, поэтому сборки ходят в него по очереди.
# Повторы скачивания настроены в .mvn/maven.config.
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    --mount=type=bind,from=maven-seed,target=/seed \
    mvn -B -q package -Dmaven.test.skip=true -Dmaven.repo.local.tail=/seed

FROM eclipse-temurin:25-jre-alpine AS runtime
RUN adduser -D -H service
USER service
WORKDIR /service
ENV PORT=8080 JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60"
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=3s --start-period=60s --retries=5 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/actuator/health
ENTRYPOINT ["java", "-jar", "service.jar"]

FROM runtime AS app
COPY --from=build /src/app/target/app.jar service.jar

FROM runtime AS emulator
COPY --from=build /src/emulator/target/emulator.jar service.jar
