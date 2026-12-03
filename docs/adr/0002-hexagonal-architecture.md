# 0002: Hexagonal architecture inside every service

**Status:** accepted

## Context
A classic 3-tier layout (controller → service → repository) lets business logic depend on the database and framework. That makes rules hard to test and hard to change.

## Decision
Use ports and adapters in every service, in every language:
- `domain`: entities and rules, no framework imports.
- `application`: use cases that depend only on the domain and port interfaces.
- `adapter/in` (REST, gRPC, Kafka consumers, schedulers) and `adapter/out` (Postgres, Redis, MongoDB, Kafka, gRPC clients) implement or call the ports.

## Consequences
- Domain and use cases are unit tested without Docker, in milliseconds.
- Adapters are integration tested against real infrastructure with Testcontainers.
- A bit more code (interfaces, mappers) than 3-tier. Worth it for the testability.
- Java services enforce the rules with ArchUnit.
