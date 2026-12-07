// order-service: Kotlin on the JVM. A gRPC CLIENT of venue-service (contract copied into api/proto).
import com.google.protobuf.gradle.id
import com.google.protobuf.gradle.proto

plugins {
    kotlin("jvm") version "2.1.20"
    kotlin("plugin.serialization") version "2.1.20" // JSON for the REST DTOs, without reflection
    id("com.google.protobuf") version "0.9.4"       // generates the gRPC server base class from the .proto
    application                                     // ./gradlew run, and installDist for the Docker image
}

group = "com.quickdrop"
version = "0.1.0-SNAPSHOT"

kotlin {
    jvmToolchain(21) // same Java as the other JVM services (Corretto 21)
}

application {
    mainClass.set("com.quickdrop.order.MainKt")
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

    // messaging: the plain Kafka client (no framework): outbox relay, courier.dispatch consumer + DLQ
    implementation("org.apache.kafka:kafka-clients:3.9.0")

    // gRPC client of venue-service (GetMenuQuote at checkout, GetMyVenues for kitchen actions)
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
    implementation("com.auth0:java-jwt:4.4.0")   // token checks, shared by REST and gRPC
    implementation("com.auth0:jwks-rsa:0.22.1")  // downloads and caches Keycloak's public keys

    // metrics: Micrometer with a Prometheus registry, HTTP timings from Ktor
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

// The venue contract (golden rule 5: it lives in venue-service; clients copy it).
// This is a COPY of venue-service's contract; the build generates the client stub from it.
sourceSets {
    main {
        proto { srcDir("api/proto") }
    }
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:$protobufVersion" }
    plugins {
        id("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:$grpcVersion" }
    }
    generateProtoTasks {
        all().forEach { task -> task.plugins { id("grpc") } }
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

tasks.check { dependsOn(integrationTest) }
