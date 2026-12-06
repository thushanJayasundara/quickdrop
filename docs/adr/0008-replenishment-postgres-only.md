# 0008: replenishment-service keeps sales history in Postgres, not MongoDB

**Status:** accepted (2026-12-06). Replaces the "MongoDB `daily_sales`" line in architecture.md.

## Context

replenishment-service consumes `StockCommitted` events. Handling one event means three writes:

1. remember the `eventId`, so a redelivered event is ignored (Kafka delivers at least once),
2. add the quantity to that day's sales,
3. maybe create a suggested purchase order (and its outbox event).

If these land in two databases, a crash between them leaves the service half done: the sale is
counted but the eventId not saved, so the redelivered event is counted again, or a purchase order
is created twice.

## Decision

Use one Postgres database (`replenishment_db`) for processed events, daily sales, policies,
purchase orders and the outbox.

- Handling a sale event is **one transaction**: save the eventId + add to the day's sales.
- Creating a suggestion is a second transaction (purchase order + its outbox row). It runs after
  the gRPC call to inventory, because a transaction must never stay open while waiting on the
  network. A partial unique index (`one SUGGESTED order per store and product`) makes sure that
  two parallel checks can never create two suggestions.

## Consequences

- Exactly-once *effect* on top of at-least-once delivery, with plain SQL.
- Daily sales are tiny (one row per store, product and day), so Postgres is more than enough.
- MongoDB stays in the stack for data that is really document-shaped (for example courier
  location history), where it fits better.
