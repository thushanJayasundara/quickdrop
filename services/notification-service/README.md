# notification-service (Java)

Live order tracking for the customer, the courier and the store. It listens to what other services
announce on Kafka and pushes one up-to-date picture of the order over WebSocket.

```
fulfillment.orders ─┐
courier.dispatch   ─┼─► notification-service ─► Redis (picture + pub/sub) ─► WebSocket ─► BFF ─► browser
courier.locations  ─┘
```

## What the customer sees

One **stage**, combined from fulfillment's order status and courier-service's delivery status:

| Stage | Message |
|---|---|
| PLACED | We got your order |
| PICKING | Your order is being picked |
| PACKED | Packed, finding a courier |
| COURIER_ASSIGNED | A courier is on the way to the store (+ ETA, live position) |
| COURIER_AT_STORE | Your courier is at the store |
| ON_THE_WAY | Your order is on the way (live position) |
| DELIVERED | Delivered, enjoy |
| CANCELLED | Your order was cancelled |

Every message is the **full picture**, not a diff: a client that missed one is right again with the next.

## Rules (unit tested, `domain` + `application`, no Spring)

- **Only forward.** Events of two topics arrive in any order, and Kafka may repeat one. A status only replaces
  an older one; a cancel is final. So applying an event is idempotent by itself: no event-id table needed.
- **The most advanced fact wins.** "Delivered" from courier-service before "handed over" from fulfillment still
  shows DELIVERED.
- **Courier privacy.** The courier's position is kept and shown only while they work on this order;
  after delivery or cancel it is dropped.
- **Who may watch:** the customer who placed the order, the courier delivering it, store staff (PICKER, ADMIN).
- **Two consumers, one order:** saves carry a version check; the loser reloads and applies its event again.

## Build plan

| Step | What | Status |
|---|---|---|
| N1 | Domain (tracking picture, stages, privacy, access rule) and use cases, unit tests | done |
| N2 | Redis store (version check) + pub/sub, Kafka consumers for 3 topics with DLQ, integration tests | next |
| N3 | WebSocket endpoint: JWT at the handshake, subscribe per order, snapshot + live updates, metrics | |
| N4 | Dockerfile, compose, CI, Prometheus/Grafana, gateway WebSocket route, live panel on the demo page | |

## Run the tests

```bash
cd services/notification-service
mvn test     # unit + architecture tests, no Docker
```
