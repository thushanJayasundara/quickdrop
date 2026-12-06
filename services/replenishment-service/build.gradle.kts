// replenishment-service: Kotlin on the JVM. R1 = domain only, so the build is small;
// Ktor, Kafka, gRPC and Postgres are added step by step in R2–R5.
plugins {
    kotlin("jvm") version "2.1.20"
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
    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
    }
}
