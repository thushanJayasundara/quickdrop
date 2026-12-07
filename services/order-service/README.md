# order-service

Restaurant orders, from the customer's checkout to the courier's hand-over. Kotlin + Ktor,
Postgres (plain JDBC + Flyway) with a transactional outbox, gRPC **client** of venue-service.
HTTP **:8085**.

```
domain/        RestaurantOrder (state machine), Checkout, DeliveryPricing, Cents, GeoPoint
application/   RestaurantOrderService (use cases + who may do what), events, ports
adapter/in/    web (Ktor REST), auth (Keycloak JWT)
adapter/out/   persistence (Postgres + outbox), venue (gRPC client)
```

```
PLACED ─accept─▶ ACCEPTED ─ready─▶ READY ─hand over─▶ PICKED_UP ─▶ DELIVERED
   └────────────────┴─────────────────┴──▶ CANCELLED (customer while PLACED; kitchen until pickup)
```

## Rules worth knowing

| Rule | Where |
|---|---|
| Prices, names and the restaurant's location come from **venue-service at checkout**, never from the browser, and are copied into the order | `Checkout.price`, `VenueGrpcClient.quote` |
| A closed restaurant, a sold-out dish, a dish from another menu: refused (422) | `Checkout` |
| Delivery fee: 1.90 € up to 1.5 km, + 0.50 € per started 500 m, nothing beyond 8 km | `DeliveryPricing`, integer cents |
| A retried checkout (same client-chosen order id) returns the same order, never a second one | `place`, the primary key |
| The customer cancels only while PLACED; the kitchen rejects until pickup | `RestaurantOrder` |
| Only the restaurant's own staff move its orders; venue-service says who works where (the kitchen user's own token is passed on, so it checks the real person) | `RestaurantOrderService.kitchenChange` |
| Someone else's order is **404**, never 403: order ids cannot be probed | `order`, `kitchenChange`, `cancel` |
| The bag is handed over only when READY and only to the courier courier-service says is **at the door** | `RestaurantOrder.handOver` |
| Order change + status history + outbox event in **one transaction** | `PostgresOrderRepository` |
| Two kitchen tablets: the second one gets 409, reload (optimistic locking) | `version` column |
| venue-service slow or down: **503 + Retry-After**, a 2 s deadline per call, one retry for UNAVAILABLE | `VenueGrpcClient` |

## API (`/api/restaurant-orders`, through the gateway on :8080)

| Method and path | Roles |
|---|---|
| `POST /quote` basket → subtotal, delivery fee, total, distance (nothing saved) | CUSTOMER |
| `POST /` `{orderId?, venueId, items: [{menuItemId, quantity}], delivery: {address, lat, lng}}` | CUSTOMER |
| `GET /mine` | CUSTOMER |
| `GET /{id}` | the customer, the restaurant's staff, ADMIN |
| `POST /{id}/cancel` `{reason}` | the customer (while PLACED), ADMIN |
| `GET /venues/{venueId}?status=PLACED,ACCEPTED` (kitchen screen, oldest first) | its staff, ADMIN |
| `POST /{id}/accept`, `/ready`, `/hand-over`, `/reject {reason}` | its staff, ADMIN |

## Kafka

**Out:** `restaurant.orders` (key = order id), from the outbox by `OutboxRelay` (claims rows with
`FOR UPDATE SKIP LOCKED`, marks them published only after Kafka acks: at least once).
`OrderPlaced`, `OrderAccepted` (with the pickup point: courier-service dispatches from it, and
learns the restaurant's location this way), `OrderReady`, `OrderPickedUp`, `OrderDelivered`,
`OrderCancelled`.

**In:** `courier.dispatch` (group `order-service`, DLQ `courier.dispatch.order-service.dlq`).
Only `orderType = RESTAURANT` is ours (groceries belong to fulfillment):

| Event | The order |
|---|---|
| `CourierAssigned` | courier + ETA shown to the kitchen and the customer |
| `CourierArrived` | courier at the door: the kitchen may hand over |
| `DeliveryCompleted` | PICKED_UP → DELIVERED (+ `OrderDelivered`) |
| `DispatchCancelled` | courier gone: the kitchen waits for a new one |

The event id is stored in `processed_events` **in the same transaction** as the order change,
so a redelivered message never applies twice; stale news (a courier for a cancelled order)
changes nothing. Broken messages go to the DLQ at once; database hiccups are retried.

## Run and test

```bash
cd services/order-service
./gradlew test               # unit: domain, use cases, REST and the gRPC client in memory
./gradlew integrationTest    # Postgres and Kafka in Docker (Testcontainers)
./gradlew run                # needs postgres, kafka, keycloak, venue-service
```

`requests.http`: order a burger, see the price preview, the kitchen accepts and marks it ready,
a simulated courier arrives (courier-service), the kitchen hands over, the courier delivers.
