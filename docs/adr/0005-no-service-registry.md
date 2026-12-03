# 0005: No Eureka or Zuul; platform DNS + Spring Cloud Gateway

**Status:** accepted

## Context
Netflix Eureka (service registry) and Zuul (gateway) were common in early Spring Cloud setups. Zuul is no longer supported by Spring Cloud. Eureka needs a client library in every service, which is awkward for Go and Ktor.

## Decision
- **Service discovery:** Docker Compose DNS locally (`http://user-service:8082`), Kubernetes Services in a cluster.
- **Gateway:** Spring Cloud Gateway inside `bff-gateway`, which also does login and rate limiting.

## Consequences
- One less moving part; discovery works the same for Go, Kotlin and Java.
- Load balancing across instances comes from the platform (Kubernetes Services).
