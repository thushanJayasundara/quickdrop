# Architecture decision records

Short notes on the big choices: what we chose, and why.

| # | Decision |
|---|---|
| [0001](0001-microservices-database-per-service.md) | Microservices with a database per service |
| [0002](0002-hexagonal-architecture.md) | Hexagonal architecture inside every service |
| [0003](0003-kafka-events-grpc-calls.md) | Kafka for events, gRPC for direct calls, transactional outbox |
| [0004](0004-keycloak-bff-jwt.md) | Keycloak + BFF gateway + JWT validated in every service |
| [0005](0005-no-service-registry.md) | No Eureka or Zuul; platform DNS + Spring Cloud Gateway |
| [0006](0006-polyglot-go-kotlin-java.md) | Go, Kotlin and Java, each where it fits |
| [0007](0007-monorepo.md) | One monorepo with independent services |
| [0008](0008-replenishment-postgres-only.md) | replenishment keeps sales history in Postgres: one transaction per event |
| [0009](0009-offer-based-dispatch.md) | Orders are offered to couriers one at a time (pay, km, 30 s to answer) |
