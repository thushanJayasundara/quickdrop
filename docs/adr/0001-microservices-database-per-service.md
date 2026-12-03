# 0001: Microservices with a database per service

**Status:** accepted

## Context
Restaurant delivery, dark store operations and courier logistics change at different speeds and have different load. Inventory reservations need strong consistency; forecasting is batch-like; courier location is high volume.

## Decision
Split by business domain into small services. Each service owns its own database schema and no service reads another service's tables. Cross-service IDs are stored as plain IDs, not foreign keys.

## Consequences
- Each service can be built, tested, scaled and deployed alone.
- No cross-service joins or transactions: we use events (eventual consistency) and the outbox pattern instead.
- For local development, one Postgres container hosts separate databases. In production each service gets its own instance.
