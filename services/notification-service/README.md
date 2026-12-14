# notification-service (Java)

Live order tracking for the customer, the courier and the store, and live **order offers** for
couriers. It listens to what other services announce on Kafka and pushes it over WebSocket.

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

## What a courier sees: offers

courier-service offers each order to one courier at a time ([ADR 0009](../../docs/adr/0009-offer-based-dispatch.md)).
This service pushes the offer to that courier's app the moment it is made, and closes it when it ends:

| courier.dispatch event | Pushed to | Message |
|---|---|---|
| `CourierOffered` | `offeredTo` | `OPEN`: pay (cents), km to pickup / customer / total, `expiresAt` |
| `OfferDeclined` | `offeredTo` | `CLOSED`: DECLINED, EXPIRED or OFFLINE |
| `CourierAssigned` | `courierId` | `CLOSED`: ACCEPTED (a second device of the same courier closes its card too) |
| `DispatchCancelled` | `offeredTo` | `CLOSED`: CANCELLED (the order was cancelled while on offer) |

Nothing is stored for offers: an app that (re)connects asks courier-service `GET /api/couriers/me/offer`,
and polls it every few seconds as a safety net. Only couriers may watch offers, and only their own
(the id comes from the token).

## Rules (unit tested, `domain` + `application`, no Spring)

- **Only forward.** Events of two topics arrive in any order, and Kafka may repeat one. A status only replaces
  an older one; a cancel is final. So applying an event is idempotent by itself: no event-id table needed.
- **The most advanced fact wins.** "Delivered" from courier-service before "handed over" from fulfillment still
  shows DELIVERED.
- **Courier privacy.** The courier's position is kept and shown only while they work on this order;
  after delivery or cancel it is dropped.
- **Who may watch:** the customer who placed the order, the courier delivering it, store staff (PICKER, ADMIN).
- **Two consumers, one order:** saves carry a version check; the loser reloads and applies its event again.

## Kafka and Redis

| | What | Why |
|---|---|---|
| in | `fulfillment.orders`, `courier.dispatch` (group `notification-service`, from the start) | order and delivery steps |
| in | `courier.locations` (same group, from the END) | an old position is worthless, so no replay after a deploy |
| dead letters | `<topic>.notification-service.dlq` | broken messages at once; others after 3 tries (200 ms, 400 ms) |
| Redis `notify:order:{id}` | the picture as JSON, expires after 24 h | a live view, not a record |
| Redis `notify:courier:{id}` | which order a courier is delivering | a position event finds its order in one lookup |
| Redis channel `notify:updates` | every change, to every instance | the instance that handled the event is rarely the one holding the customer's WebSocket |
| Redis channel `notify:offers` | every offer opened or closed, to every instance | the same, for the courier's WebSocket |

- **Version check inside Redis:** one Lua script reads the stored version, compares and writes, atomically.
- **Unlink only your own link:** a late "delivered" for an old job never removes the courier's link to a newer job.
- **Pub/sub is fire-and-forget**, on purpose: every message is the full picture, and a reconnecting client gets a fresh snapshot.

## WebSocket `/ws/tracking` (port 8091)

```
client → {"type":"subscribe","orderId":"…"}    server → {"type":"snapshot","order":{…}}, then {"type":"update","order":{…}} …
client → {"type":"unsubscribe","orderId":"…"}
client → {"type":"ping"}                        server → {"type":"pong"}
client → {"type":"watch-offers"}                server → {"type":"watching-offers"}, then {"type":"offer","offer":{"state":"OPEN|CLOSED",…}} …
errors   {"type":"error","orderId":"…","code":"NOT_FOUND | FORBIDDEN | BAD_REQUEST | TOO_MANY","message":"…"}
```

- **The handshake is an HTTP GET**, checked like any API call: a valid Keycloak JWT in `Authorization`
  (the BFF adds it with TokenRelay). No token → 401, no socket.
- **Who may watch is checked per subscription** in the application core (customer of the order, its courier,
  PICKER/ADMIN). A refused subscription gets `FORBIDDEN` and no later updates.
- **Origin check** (`ALLOWED_ORIGINS`): the BFF opens sockets with the browser's cookie, so a page on another
  site must not be able to open one in the user's name (cross-site WebSocket hijacking) → 403.
- **Subscribe, then snapshot**: the subscription is registered before the snapshot is read, so no update falls
  in between. Messages are full pictures; a client keeps the one with the newest `updatedAt`.
- **Slow clients** are cut off (5 s or 64 KB behind) instead of slowing everyone down. At most 20 orders per connection.
- `NOT_FOUND` right after checkout is normal: the first event is still on its way. Retry in a second.

Metrics: `notification_ws_sessions`, `notification_ws_watched_orders`, `notification_ws_subscribe_total{result}`,
`notification_ws_updates_delivered_total`, `notification_ws_watching_couriers`, `notification_ws_offers_delivered_total`, plus Spring Kafka's listener timers (`spring_kafka_listener_*`).

## Build plan

| Step | What | Status |
|---|---|---|
| N1 | Domain (tracking picture, stages, privacy, access rule) and use cases, unit tests | done |
| N2 | Redis store (version check) + pub/sub, Kafka consumers for 3 topics with DLQ, integration tests | done |
| N3 | WebSocket endpoint: JWT at the handshake, subscribe per order, snapshot + live updates, metrics | done |
| N4 | Dockerfile, compose, CI, Prometheus/Grafana, gateway WebSocket route, live panel on the demo page | done |
| N5 | Courier offers: `watch-offers`, push on `CourierOffered` / close on decline, expiry, accept, cancel | done |

## Run

```bash
docker compose -f infra/docker-compose.yml --profile apps up -d --build notification-service bff-gateway
```

Open http://localhost:8080, log in, place an order: the **Live tracking** panel follows it through
picking, packing, courier assigned (with ETA and position), on the way, delivered.
Grafana → quickdrop · Global Marts → row **Live tracking**. CI: `.github/workflows/notification-service.yml`.

## Run the tests

```bash
cd services/notification-service
mvn test     # unit + architecture tests, no Docker
mvn verify   # + integration tests: real Redis and Kafka in Docker (Testcontainers)
```
