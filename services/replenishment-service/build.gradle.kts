// replenishment-service: Kotlin on the JVM. Dependencies are added step by step (R1 → R5).
plugins {
    kotlin("jvm") version "2.1.20"
    kotlin("plugin.serialization") version "2.1.20" // JSON for events, without reflection
}

group = "com.quickdrop"
version = "0.1.0-SNAPSHOT"

kotlin {
    jvmToolchain(21) // same Java as user-service (Corretto 21)
}

repositories {
    mavenCentral()
}

dependencies {
    // persistence: plain JDBC + connection pool + migrations
    implementation("org.postgresql:postgresql:42.7.5")
    implementation("com.zaxxer:HikariCP:6.2.1")
    implementation("org.flywaydb:flyway-core:11.1.0")
    implementation("org.flywaydb:flyway-database-postgresql:11.1.0")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")

    // messaging: the plain Kafka client (no framework), consumer + DLQ producer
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

// Unit tests (fast, no Docker) and integration tests (*IT, real Postgres in Docker) run separately,
// like user-service's surefire / failsafe split.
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
