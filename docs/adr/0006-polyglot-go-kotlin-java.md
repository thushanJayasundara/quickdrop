# 0006: Go, Kotlin and Java, each where it fits

**Status:** accepted

## Decision

| Language | Services | Why |
|---|---|---|
| **Go** | inventory, fulfillment, courier | High-throughput, latency-sensitive paths (reservations, pick flow, location updates); small binaries, simple concurrency |
| **Kotlin (Ktor)** | catalog, replenishment, venue, order | Expressive domain modelling for pricing and forecasting logic; lightweight Ktor with coroutines |
| **Java (Spring)** | bff-gateway, user, notification | Spring Cloud Gateway and Spring Security are the strongest fit for the edge and identity-adjacent services |

## Consequences
- Each service follows the same hexagonal structure, so moving between languages is easy.
- Shared contracts live in `.proto` files (gRPC) and the event envelope in `docs/architecture.md`, never in shared code libraries.
