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
    // C1 is the pure domain: no framework, no database, nothing to add yet.

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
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
