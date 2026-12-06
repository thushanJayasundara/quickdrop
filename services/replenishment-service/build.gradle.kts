// replenishment-service: Kotlin on the JVM. Dependencies are added step by step (R1 → R5).
import com.google.protobuf.gradle.id

plugins {
    kotlin("jvm") version "2.1.20"
    kotlin("plugin.serialization") version "2.1.20" // JSON for events and REST, without reflection
    id("com.google.protobuf") version "0.9.4"       // generates the inventory gRPC client from the .proto
    application                                     // ./gradlew run, and installDist for the Docker image
}

group = "com.quickdrop"
version = "0.1.0-SNAPSHOT"

kotlin {
    jvmToolchain(21) // same Java as user-service (Corretto 21)
}

application {
    mainClass.set("com.quickdrop.replenishment.MainKt")
}

repositories {
    mavenCentral()
}

val ktorVersion = "3.1.2"
val grpcVersion = "1.68.1"
val protobufVersion = "4.28.3"

dependencies {
    // persistence: plain JDBC + connection pool + migrations
    implementation("org.postgresql:postgresql:42.7.5")
    implementation("com.zaxxer:HikariCP:6.2.1")
    implementation("org.flywaydb:flyway-core:11.1.0")
    implementation("org.flywaydb:flyway-database-postgresql:11.1.0")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")

    // messaging: the plain Kafka client (no framework), consumer + DLQ producer
    implementation("org.apache.kafka:kafka-clients:3.9.0")

    // gRPC client to inventory-service (Java gRPC: works from Kotlin as is)
    implementation("io.grpc:grpc-netty-shaded:$grpcVersion")
    implementation("io.grpc:grpc-protobuf:$grpcVersion")
    implementation("io.grpc:grpc-stub:$grpcVersion")
    implementation("com.google.protobuf:protobuf-java:$protobufVersion")
    compileOnly("org.apache.tomcat:annotations-api:6.0.53") // @Generated in the generated code (Java 9+)

    // REST: Ktor on Netty, JSON, JWT
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-server-auth:$ktorVersion")
    implementation("io.ktor:ktor-server-auth-jwt:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("com.auth0:java-jwt:4.4.0")   // token parsing (also used by Ktor's auth-jwt)
    implementation("com.auth0:jwks-rsa:0.22.1")  // downloads and caches Keycloak's public keys

    // metrics: Micrometer (like Spring Boot) with a Prometheus registry, HTTP timings from Ktor
    implementation("io.ktor:ktor-server-metrics-micrometer:$ktorVersion")
    implementation("io.micrometer:micrometer-registry-prometheus:1.14.5")

    implementation("org.slf4j:slf4j-api:2.0.16")
    runtimeOnly("ch.qos.logback:logback-classic:1.5.16")

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.grpc:grpc-inprocess:$grpcVersion")
    // 1.21.x works with Docker Engine 29 (1.20.x does not, see user-service)
    testImplementation(platform("org.testcontainers:testcontainers-bom:1.21.4"))
    testImplementation("org.testcontainers:postgresql")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:kafka")
}

// src/main/proto/inventory/v1/inventory.proto is a COPY of inventory-service's contract.
protobuf {
    protoc { artifact = "com.google.protobuf:protoc:$protobufVersion" }
    plugins {
        id("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:$grpcVersion" }
    }
    generateProtoTasks {
        all().forEach { task -> task.plugins { id("grpc") } }
    }
}

// Fails the build if the copy drifted from the original (same idea as fulfillment's make proto-check).
val protoCheck by tasks.registering {
    description = "Checks that the inventory.proto copy matches inventory-service's original."
    group = "verification"
    val copy = file("src/main/proto/inventory/v1/inventory.proto")
    val original = file("../inventory-service/api/proto/inventory/v1/inventory.proto")
    doLast {
        if (original.exists() && original.readText() != copy.readText()) {
            throw GradleException("inventory.proto copy is out of date: cp ${original.path} ${copy.path}")
        }
    }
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

tasks.check { dependsOn(integrationTest, protoCheck) }
