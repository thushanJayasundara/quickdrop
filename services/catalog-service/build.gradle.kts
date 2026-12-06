// catalog-service: Kotlin on the JVM. Dependencies are added step by step (C1 → C5), like replenishment.
plugins {
    kotlin("jvm") version "2.1.20"
    application // ./gradlew run, and installDist for the Docker image
}

group = "com.quickdrop"
version = "0.1.0-SNAPSHOT"

kotlin {
    jvmToolchain(21) // same Java as the other JVM services (Corretto 21)
}

application {
    mainClass.set("com.quickdrop.catalog.MainKt")
}

repositories {
    mavenCentral()
}

dependencies {
    // persistence (C2): plain JDBC + connection pool + migrations, same versions as replenishment
    implementation("org.postgresql:postgresql:42.7.5")
    implementation("com.zaxxer:HikariCP:6.2.1")
    implementation("org.flywaydb:flyway-core:11.1.0")
    implementation("org.flywaydb:flyway-database-postgresql:11.1.0")

    // event payloads are built with buildJsonObject: no serialization compiler plugin needed yet
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")

    // messaging (C3): the plain Kafka client (no framework), consumer + DLQ producer + outbox relay
    implementation("org.apache.kafka:kafka-clients:3.9.0")

    implementation("org.slf4j:slf4j-api:2.0.16")
    runtimeOnly("ch.qos.logback:logback-classic:1.5.16")

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // 1.21.x works with Docker Engine 29 (1.20.x does not, see user-service)
    testImplementation(platform("org.testcontainers:testcontainers-bom:1.21.4"))
    testImplementation("org.testcontainers:postgresql")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:kafka")
}

// Unit tests (fast, no Docker) and integration tests (*IT, real Postgres and Kafka in Docker)
// run separately, like user-service's surefire / failsafe split.
tasks.test {
    useJUnitPlatform()
    exclude("**/*IT.class")
    testLogging { events("passed", "failed", "skipped") }
}

val integrationTest by tasks.registering(Test::class) {
    description = "Runs the *IT integration tests (Docker needed)."
    group = "verification"
    useJUnitPlatform()
    include("**/*IT.class")
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    shouldRunAfter(tasks.test)
    testLogging { events("passed", "failed", "skipped") }
}

tasks.check { dependsOn(integrationTest) }
