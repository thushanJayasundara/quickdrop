# 0003: Kafka for events, gRPC for direct calls, transactional outbox

**Status:** accepted

## Context
Some interactions need an immediate answer (can this order's stock be reserved?). Others are notifications that other services react to in their own time (an order was packed).

## Decision
- **gRPC** for synchronous calls where the caller must know the result now: reserve / commit / release stock, get prices, get stock levels.
- **Kafka** for domain events. Topics are keyed by the aggregate (orderId, storeId:productId) to keep per-aggregate order.
- **Transactional outbox**: producers write events to an `outbox` table in the same database transaction as the state change; a relay publishes them.
- **Idempotent consumers**: consumers store handled `eventId`s and skip duplicates; failures go to a dead-letter topic after retries.

## Consequences
- No lost or phantom events when a service crashes between saving and publishing.
- At-least-once delivery is safe because consumers are idempotent.
- gRPC calls need timeouts and clear failure handling; reservations expire (TTL) so a crash never locks stock forever.
