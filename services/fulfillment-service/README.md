# fulfillment-service (Go)

Grocery orders inside a dark store: from "customer pressed checkout" to "bag handed to the courier".

```
PLACED ──start──▶ PICKING ──finish──▶ PICKED ──pack──▶ PACKED ──hand over──▶ HANDED_OVER
   │                 │                   │
   └─────────────────┴──────cancel───────┴──▶ CANCELLED
```

| Promise | How |
|---|---|
| **An order always has its stock** | It is created only after inventory reserved every line (gRPC `ReserveStock`) |
| **No stock locked by a ghost order** | If saving fails after reserving, the reservation is released again (compensation); inventory's timeout job is the safety net |
| **Safe checkout retries** | The client may send its own `orderId`; a retry returns the same order and reserves nothing twice |
| **Two pickers never fill one bag** | Optimistic locking: `UPDATE ... WHERE version = loaded`; the loser gets 409 |
| **Short picks are honest** | Packing commits only the picked quantities in inventory; the rest goes back on sale |
| **Fast picking** | The pick list is sorted in a snake walk through the aisles (A up, B down, C up ...) |
| **Inventory slow or down ≠ checkout hangs** | 2 s deadline per attempt, 3 attempts with backoff on temporary errors only, then 503 + `Retry-After` |
| **Every change is announced exactly as saved** | Transactional outbox → relay → Kafka `fulfillment.orders` (key = orderId) |

## Layout (hexagonal)

```
cmd/fulfillment/main.go          composition root: wires everything, graceful shutdown
internal/domain/                 Order state machine, pick rules, walking order (no dependencies)
internal/app/                    use cases + ports (OrderRepository, Stock)
internal/adapters/in/httpapi     REST for the customer app and the picker screen
internal/adapters/in/auth        Keycloak JWT check (JWKS), roles per route
internal/adapters/out/postgres   orders, lines, shelf slots, outbox (pgx, goose migrations)
internal/adapters/out/inventoryclient  gRPC client to inventory: deadlines, retries, error mapping
internal/adapters/out/kafka      outbox publisher
internal/outbox                  event envelope + relay
internal/telemetry               Prometheus metrics
api/proto/inventory/v1           COPY of inventory's contract (make proto / make proto-check)
```

## Prices at checkout (catalog GetPrices)

```
checkout ──▶ catalog GetPrices (name + price per line) ──▶ inventory ReserveStock ──▶ order saved
```

- Catalog is asked **first** because it only reads: a product the store does not sell (422) or
  catalog being down (503, `Retry-After`) stops the checkout before any stock is locked.
- Name and unit price are **copied into the order line** (snapshot, migration 00003). A later
  price change never touches a placed order.
- `subtotalCents` = ordered × price; `chargedCents` = picked × price, so short-picked items are not charged.
- A retried checkout (same order id) returns the saved order without asking catalog again.
- `internal/adapters/out/catalogclient`: deadline per attempt, retries with backoff, token forwarded
  (same shape as `inventoryclient`). The contract is a copy of catalog's `.proto` (`make proto`, `make proto-check`).

## REST API (port 8089)

| Method and path | Roles |
|---|---|
| `POST /api/fulfillment/orders` | CUSTOMER, ADMIN (customer id = token `sub`) |
| `GET /api/fulfillment/orders/{id}` | owner customer, PICKER, COURIER, ADMIN (others get 404) |
| `POST /api/fulfillment/orders/{id}/cancel` | owner customer, staff |
| `GET /api/fulfillment/stores/{storeId}/queue[?status=PICKED,PACKED]` | PICKER, ADMIN |
| `GET /api/fulfillment/orders/{id}/pick-list` | PICKER, ADMIN |
| `POST .../start-picking`, `.../picks`, `.../shorts`, `.../finish-picking`, `.../pack` | PICKER, ADMIN |
| `POST .../hand-over` | PICKER, COURIER, ADMIN |
| `GET /healthz`, `GET /metrics` | public |

Errors are RFC 9457 `application/problem+json`: 400 bad JSON or id, 401/403 auth, 404, 409 wrong state / no stock / changed meanwhile, 422 business rule, 503 inventory unavailable.

## Run

```bash
docker compose -f ../../infra/docker-compose.yml up -d   # infra
(cd ../inventory-service && make run)                     # inventory on :8088 / :9088
make run                                                  # fulfillment on :8089
```
Then run `requests.http` in IntelliJ top to bottom: 19 checks, the whole order story.

Or everything in Docker: `docker compose -f ../../infra/docker-compose.yml --profile apps up -d --build`.

## Test

```bash
make test         # domain, use cases, REST, auth, gRPC client (in-memory gRPC server), relay
make it           # + Postgres integration tests (Testcontainers, Docker needed)
make proto-check  # the inventory.proto copy still matches the original
```

## Configuration

| Variable | Default |
|---|---|
| `DATABASE_URL` | `postgres://quickdrop:quickdrop@localhost:5432/fulfillment_db?sslmode=disable` |
| `HTTP_PORT` | `8089` |
| `INVENTORY_GRPC_ADDR` | `localhost:9088` |
| `CATALOG_GRPC_ADDR` / `CATALOG_TIMEOUT` | `localhost:9086` / `1s` |
| `INVENTORY_TIMEOUT` / `INVENTORY_ATTEMPTS` | `2s` / `3` |
| `KAFKA_BROKERS` / `OUTBOX_INTERVAL` | `localhost:29092` / `1s` |
| `AUTH_ENABLED` | `true` |
| `JWKS_URL` / `EXPECTED_ISSUER` | local Keycloak |

## Metrics

| Metric | Question it answers |
|---|---|
| `fulfillment_order_events_total{event}` | Orders placed, packed, cancelled per minute |
| `fulfillment_inventory_call_duration_seconds{method,code}` | Is inventory healthy from our side? (one sample per attempt, so retries show) |
| `fulfillment_http_request_duration_seconds{route,code}` | Latency per endpoint |
| `fulfillment_outbox_publish_failures_total` | Are events stuck because Kafka is down? |

## Next steps (production)

- Service-account token (client credentials) for calls not started by a user, e.g. a Kafka consumer
- mTLS between services; OpenTelemetry traces across REST → gRPC → Kafka
- Listen to `inventory.stock` / courier events; picker app UI in React
