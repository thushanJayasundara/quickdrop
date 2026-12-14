# quickdrop architecture

![Front end to back end](diagrams/frontend-to-backend.svg)

![Backend service communication](diagrams/backend-communication.svg)

This document holds the full design. Short reasons for each big choice are in [adr/](adr).

## 1. Domains and services

| Domain | Service | Language | Owns |
|---|---|---|---|
| Platform | **bff-gateway** | Java · Spring Cloud Gateway + Spring Security | Login with Keycloak, HttpOnly session cookie, adds the JWT to downstream calls, routing, rate limiting |
| Platform | **user-service** | Java · Spring Boot | Profiles, delivery addresses, link between staff users and their workplace |
| Platform | **notification-service** | Java · Spring Boot | Listens to Kafka and pushes live updates to the browser (WebSocket) |
| Restaurant delivery | **venue-service** | Kotlin · Ktor | Restaurants and menus |
| Restaurant delivery | **order-service** | Kotlin · Ktor | Restaurant orders and their status |
| Marts (dark store) | **catalog-service** | Kotlin · Ktor | Products, prices per store, markdown rules |
| Marts | **inventory-service** | Go | Stock per store, reservations, expiry lots, shelf locations, stock ledger |
| Marts | **fulfillment-service** | Go | Grocery orders, pick tasks in walking order, packing, hand-over |
| Marts | **replenishment-service** | Kotlin · Ktor | Sales history, demand forecasts, reorder points, purchase orders |
| Logistics | **courier-service** | Go | Courier live location, order offers to the nearest courier (pay, km, accept/decline) for **both** order types |

Identity is handled by **Keycloak** (users, passwords, roles, tokens). `user-service` stores everything else about a user and is linked by the Keycloak user ID (the JWT `sub` claim).

### Ports

| Service | HTTP | gRPC |
|---|---|---|
| bff-gateway | 8080 | — |
| keycloak | 8081 | — |
| user-service | 8082 | — |
| notification-service | 8083 | — |
| venue-service | 8084 | 9084 |
| order-service | 8085 | — |
| catalog-service | 8086 | 9086 |
| replenishment-service | 8087 | — |
| inventory-service | 8088 | 9088 |
| fulfillment-service | 8089 | 9089 |
| courier-service | 8090 | — |
| frontend | 3000 | — |

## 2. Inside a service: hexagonal architecture

Every service uses ports and adapters:

```
adapters/in   (REST, gRPC server, Kafka consumer, scheduler)
      │ calls
application   (use cases)  ──uses──▶  ports (interfaces)
      │                                   ▲
domain        (entities, rules)           │ implemented by
                                   adapters/out (Postgres, Redis, Mongo, outbox relay → Kafka, gRPC clients)
```

Rules:
- `domain` imports nothing from frameworks, databases or adapters.
- `application` depends only on `domain` and its own port interfaces.
- Adapters depend inward, never the other way round.
- The Java services enforce this with ArchUnit tests; the Go services use the `internal/` layout and import checks in review.

Go layout:

```
<service>/
├── cmd/<service>/main.go
├── internal/domain/  internal/app/  internal/ports/
├── internal/adapters/in/{grpc,http,kafka,scheduler}/
├── internal/adapters/out/{postgres,redis,outbox,grpcclient}/
├── api/proto/<service>.proto
└── test/integration/
```

Java / Kotlin layout:

```
<package>/
├── domain/                 entities, value objects, rules, domain exceptions
├── application/port/in/    use case interfaces + commands
├── application/port/out/   repository / publisher interfaces
├── application/service/    use case implementations (no framework annotations)
├── adapter/in/web/         REST controllers, DTOs, error handling
├── adapter/out/persistence JPA / SQL adapters
└── config/                 wiring and security
```

## 3. Communication

Diagrams: [communication.md](communication.md) (platform map and one grocery order end to end).

### gRPC (needs an answer now)

| Caller → callee | Calls |
|---|---|
| fulfillment → inventory | `ReserveStock`, `CommitReservation`, `ReleaseReservation`, `GetPickLocations` |
| fulfillment → catalog | `GetPrices` |
| replenishment → inventory | `GetStockLevels` |
| order → venue | `GetMenuQuote`, `GetMyVenues` (the customer's / kitchen user's own token is passed on) |

### Kafka (this happened)

| Topic | Key | Events |
|---|---|---|
| `fulfillment.orders` | orderId | OrderPlaced, OrderPicked, OrderPacked, OrderHandedOver, OrderCancelled |
| `inventory.stock` | storeId:productId | StockReserved, StockReleased, StockCommitted, StockReceived, StockAdjusted, LotNearExpiry |
| `replenishment.purchase-orders` | purchaseOrderId | PurchaseOrderCreated, PurchaseOrderReceived |
| `catalog.prices` | storeId:productId | PriceChanged |
| `restaurant.orders` | orderId | OrderPlaced, OrderAccepted, OrderPickedUp, OrderDelivered, OrderCancelled |
| `courier.dispatch` | orderId | CourierOffered, OfferDeclined, CourierAssigned, CourierArrived, DeliveryCompleted, DispatchCancelled |
| `courier.locations` | courierId | CourierLocationUpdated |
| `user.profiles` | userId | UserRegistered |

Keys keep all events for one order, or one product in one store, in order.

Every event uses one envelope:

```json
{
  "eventId": "uuid",
  "eventType": "OrderPlaced",
  "occurredAt": "2026-12-03T16:00:00Z",
  "aggregateId": "uuid",
  "version": 1,
  "payload": { }
}
```

Reliability rules:
- **Producers** write to an `outbox` table in the same transaction as the data. A relay publishes the rows to Kafka.
- **Consumers** record `eventId` in `processed_events` and skip duplicates (Kafka delivers at least once).
- Failed messages go to `<topic>.dlq` after retries.

## 4. Main flows

### Grocery order (dark store)

1. Customer places an order: React → bff-gateway → fulfillment `POST /orders`.
2. fulfillment → catalog `GetPrices` (gRPC).
3. fulfillment → inventory `ReserveStock` (gRPC, atomic, with a TTL).
4. Order and pick task saved in walking order; `OrderPlaced` published.
5. Picker picks on the picker screen; a short pick adjusts the order.
6. Packed → inventory `CommitReservation` → `StockCommitted`; `OrderPacked` published.
7. courier-service offers the order to the nearest free courier (`CourierOffered`, pushed to their app); they accept → `CourierAssigned` (decline or 30 s → the next courier, [ADR 0009](adr/0009-offer-based-dispatch.md)).
8. Hand-over → `OrderHandedOver`; the UI updates live.

### Restaurant order

1. Customer orders: order-service `POST /api/restaurant-orders` → venue `GetMenuQuote` (gRPC, prices and availability now) → `OrderPlaced`.
2. Restaurant accepts → `OrderAccepted`.
3. courier-service offers it to the nearest free courier (pay includes the ride to the customer); accepted → `CourierAssigned`.
4. Pickup and delivery → `OrderPickedUp`, `OrderDelivered`.

Restaurant order states: `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, with `CANCELLED` (customer while placed, kitchen until pickup). The courier (assigned, at the door) is tracked beside the status, from `courier.dispatch`; the bag is handed over only when READY and the courier is at the door.

### Replenishment loop

1. replenishment consumes `StockCommitted` and adds it to `daily_sales` (Postgres, see ADR 0008).
2. Forecast job (scheduled or button): moving average / simple exponential smoothing.
3. Reorder point = average daily demand × lead time + safety stock.
4. If on hand + on order ≤ reorder point → purchase order rounded up to the vendor pack size → `PurchaseOrderCreated`.
5. Delivery received in the ops dashboard → inventory `ReceiveStock` → `StockReceived` → purchase order marked received.

### Markdown loop

inventory's daily scan finds lots that expire soon → `LotNearExpiry` → catalog applies the markdown rule → `PriceChanged`.

## 5. Data

One Postgres container runs a separate database per service for local development. In production each would be its own instance. No service reads another service's tables; IDs from other services are stored as plain IDs, not foreign keys.

### user_db (user-service)

| Table | Columns |
|---|---|
| `user_profiles` | id, keycloak_id (unique), email, full_name, phone, role, workplace_id, created_at, updated_at, version |
| `addresses` | id, profile_id → user_profiles, label, street, postal_code, city, lat, lng, is_default |

### inventory_db (inventory-service)

| Table | Columns |
|---|---|
| `stores` | id, name, lat, lng |
| `stock_items` | store_id + product_id (PK), on_hand, reserved, version |
| `stock_lots` | id, store_id, product_id, quantity, expires_at, received_at |
| `stock_movements` | id, store_id, product_id, delta, reason, ref_id, at (ledger of every change) |
| `shelf_locations` | store_id + product_id (PK), aisle, bay, walk_sequence |
| `reservations` | id, order_id (unique), store_id, status, expires_at |
| `reservation_lines` | reservation_id + product_id (PK), quantity |

Overselling protection, one statement, no locks:

```sql
UPDATE stock_items
SET reserved = reserved + :qty, version = version + 1
WHERE store_id = :store AND product_id = :product AND on_hand - reserved >= :qty;
-- 0 rows updated = not enough stock
```

### fulfillment_db (fulfillment-service)

| Table | Columns |
|---|---|
| `orders` | id, customer_id, store_id, status, total_cents, version, created_at |
| `order_lines` | order_id + product_id (PK), name_snapshot, unit_price_cents, quantity |
| `pick_tasks` | id, order_id, picker_id, status, started_at, completed_at |
| `pick_lines` | task_id + product_id (PK), quantity, picked_quantity, aisle, walk_sequence |

### catalog_db (catalog-service)

`products` (id, sku, name, category, shelf_life_days) · `store_prices` (store_id, product_id, base_price_cents, current_price_cents) · `markdown_rules` (category, days_before_expiry, discount_pct)

### replenishment_db (replenishment-service)

Postgres: `vendors` · `vendor_products` (vendor_id, product_id, cost_cents, lead_time_days, pack_size) · `reorder_params` (store_id, product_id, safety_stock) · `purchase_orders` · `purchase_order_lines`

MongoDB: `daily_sales` {storeId, productId, date, qty} · `forecasts` {storeId, productId, method, generatedAt, daily[]}

### venue_db, order_db, courier_db

- `venues` (id, name, cuisine, address, lat, lng, is_open, prep_minutes, version) · `menu_items` (id, venue_id, name, description, category, price_cents, available, version) · `venue_staff` (venue_id, user_id) · `venue_invites` (venue_id, email): staff are invited by email and linked to their Keycloak id on their first verified login
- `orders` (id, customer_id, venue_id, status, subtotal_cents, delivery_fee_cents, delivery_lat, delivery_lng, courier_id, version, created_at) · `order_items` (name_snapshot, unit_price_cents, quantity) · `order_status_history`
- `couriers` (id, user_id, vehicle, status) · `assignments` (id, order_id, order_type, courier_id, status, assigned_at); live positions in Redis GEO (`GEOADD`, `GEOSEARCH`)

### Shared conventions

- Money is stored as integer cents, never floating point.
- Prices and names are copied into order lines when the order is placed (`*_snapshot`).
- `version` columns give optimistic locking.
- Every service that publishes has an `outbox` table; every consumer has `processed_events`.

## 6. Security

- **Keycloak** realm `quickdrop` holds users and roles: `CUSTOMER`, `VENUE`, `PICKER`, `COURIER`, `ADMIN`.
- **bff-gateway** uses Spring Security OAuth2 Client (authorization code + PKCE). The browser only gets an HttpOnly, SameSite session cookie. The gateway attaches the access token when it forwards requests.
- **Every service validates the JWT itself** with Keycloak's public keys (JWKS): Spring resource server in Java, `ktor-server-auth-jwt` in Kotlin, `golang-jwt` + `keyfunc` in Go.
- Ownership checks ("a VENUE user can only accept orders for their own venue") live in the application core and are unit tested.
- Tokens: short-lived access tokens (5 minutes), refresh handled by the gateway.
- Local Docker note: browsers reach Keycloak at `localhost:8081` but services reach it at `keycloak:8080`. Services download keys from the internal URL and check the issuer against the public one (`QUICKDROP_EXPECTED_ISSUER`).
- Production next step: mTLS between services, Kafka SASL/TLS.

## 7. Observability

- Each service exports traces and metrics with OpenTelemetry to an OpenTelemetry Collector.
- Collector → **Prometheus** (metrics) and **Tempo** (traces); **Grafana** shows both.
- Logs are JSON with `traceId` so a log line can be matched to its trace.
- Key metrics: reservation success/fail rate, pick time per order, Kafka consumer lag, forecast error.

## 8. Testing

| Level | Java | Kotlin | Go |
|---|---|---|---|
| Unit (domain + use cases) | JUnit 5 + Mockito / fakes | JUnit 5 + MockK | `testing` + testify |
| Integration (adapters) | `@SpringBootTest` + Testcontainers | Ktor `testApplication` + Testcontainers | testcontainers-go |
| Architecture rules | ArchUnit | Konsist or ArchUnit | import review |
| End-to-end | one Playwright test across the whole system | | |

Integration tests create their own signing key and sign test tokens, so they never need a running Keycloak.

## 9. Frontend

React + Vite + TypeScript, Tailwind, TanStack Query, React Router, Leaflet with OpenStreetMap.

| View | Role | Screens |
|---|---|---|
| Customer | CUSTOMER | Restaurants and grocery shop → cart → checkout → live tracking map |
| Restaurant | VENUE | Incoming orders → accept / reject → ready |
| Picker | PICKER | Pick list in walking order → mark picked / short pick → packed |
| Store ops | ADMIN | Stock levels, expiring lots, reorder suggestions, purchase orders, receive delivery |
| Courier | COURIER | Assigned order → picked up → delivered (+ ride simulator) |
