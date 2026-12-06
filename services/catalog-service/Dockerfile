# Stage 1: build with Gradle (the wrapper downloads Gradle; dependencies are cached in a layer)
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies > /dev/null
COPY api api
COPY src src
RUN ./gradlew --no-daemon installDist -x test

# Stage 2: distroless Java 21 = a JRE and nothing else (no shell, no package manager), non-root.
FROM gcr.io/distroless/java21-debian12:nonroot
COPY --from=build /src/build/install/catalog-service/lib /app/lib
EXPOSE 8086 9086
# MaxRAMPercentage: the JVM sizes its heap from the container's memory limit, not the host's.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-cp", "/app/lib/*", "com.quickdrop.catalog.MainKt"]
