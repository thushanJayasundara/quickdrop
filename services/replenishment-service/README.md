# replenishment-service (Kotlin)

Keeps the dark store's shelves full: learns from what sells, forecasts demand, and suggests purchase
orders **before** a product runs out. A buyer approves; the delivery closes the loop.

```
inventory.stock ──Kafka──▶ StockCommitted → sales per day ──▶ forecast ──▶ below reorder point?
                                                                              │ yes
                         inventory GetStockLevels (gRPC, service account) ◀───┤
                                                                              ▼
       buyer (REST) ── approve ──▶ PurchaseOrder SUGGESTED → ORDERED ──▶ outbox ──▶ replenishment.purchase-orders
inventory.stock ──Kafka──▶ StockReceived(refId = purchase order) ──▶ RECEIVED
```

## The rules

| Rule | How |
|---|---|
| Forecast | Exponential smoothing over 28 days (alpha 0.3); days without sales count as 0 |
| Safety stock | z × σ(daily demand) × √(lead time + review period); z = 1.65 ≈ 95 % of days without running out |
| Reorder point | demand during lead time + safety stock |
| Order quantity | up to demand for lead time + review period + safety stock, rounded **up** to full packs, at least the supplier minimum |
| **Stock position** | on hand − reserved + **already on order**: without "on order" every sale during a delivery would order again |
| One suggestion per product | Partial unique index `WHERE status = 'SUGGESTED'`: two parallel checks can never create two |
| Humans decide | The service only suggests; a buyer approves (and may change the quantity) |

## Reliability

| Concern | How |
|---|---|
| Kafka redelivers a sale | `processed_events` + daily sales in **one transaction** (ADR 0008): counted once |
| Broken message | `PoisonMessageException` → `inventory.stock.dlq` at once, with the reason in headers |
| Temporary failure (DB) | 3 attempts with backoff, then DLQ |
| Offsets | committed **after** handling: at-least-once |
| Inventory down during a check | the sale stays counted; the next sale checks again (2 s gRPC deadline) |
| Events out | transactional outbox → relay (`FOR UPDATE SKIP LOCKED`, acks=all) → Kafka |
| No user to act for | OAuth2 **client credentials**: the service's own Keycloak token, cached and renewed |

## Layout (hexagonal)

```
domain/                      Forecaster, ReorderPolicy, Replenisher, PurchaseOrder (pure Kotlin)
application/                 ReplenishmentService + ports (SalesRepository, PurchaseOrderRepository, StockLevels ...)
adapter/in/kafka             StockEventHandler (JSON → use case), KafkaStockConsumer (poll, retry, DLQ, commit)
adapter/in/web               Ktor REST, JWT (Keycloak JWKS), problem+json
adapter/out/persistence      JDBC + HikariCP + Flyway
adapter/out/inventory        gRPC client (generated from the inventory.proto copy) + client-credentials tokens
adapter/out/messaging        outbox relay
telemetry/                   Micrometer metrics
Main.kt                      composition root, graceful shutdown
```

## REST API (port 8087)

| Method and path | Roles |
|---|---|
| `GET /api/replenishment/stores/{storeId}/purchase-orders?status=SUGGESTED` | ADMIN, PICKER |
| `GET /api/replenishment/purchase-orders/{id}` | ADMIN, PICKER |
| `POST /api/replenishment/purchase-orders/{id}/approve` `{"quantity": 36}` (optional) | ADMIN |
| `POST /api/replenishment/purchase-orders/{id}/cancel` | ADMIN |
| `GET` / `PUT /api/replenishment/stores/{s}/products/{p}/policy` | read ADMIN, PICKER; change ADMIN |
| `POST /api/replenishment/stores/{s}/products/{p}/check` | ADMIN (run the decision now) |
| `GET /healthz`, `GET /metrics` | public |

## Run and test

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./gradlew test               # unit tests: domain, use cases, Kafka handler, REST, gRPC client
./gradlew integrationTest    # Postgres + Kafka with Testcontainers (Docker needed)
./gradlew check              # both + protoCheck
./gradlew run                # needs infra, inventory-service and the Keycloak client (below)
```

Keycloak client (once, for an existing Keycloak): `infra/keycloak/add-service-clients.sh`, or create
`replenishment-service` in the quickdrop realm with *Client authentication* and *Service accounts roles*
on, and start with `CLIENT_SECRET=<its secret>`.

Demo: `requests.http`, top to bottom.

## Configuration

| Variable | Default |
|---|---|
| `HTTP_PORT` | `8087` |
| `DATABASE_URL` / `DATABASE_USER` / `DATABASE_PASSWORD` | `jdbc:postgresql://localhost:5432/replenishment_db` / `quickdrop` / `quickdrop` |
| `KAFKA_BROKERS` | `localhost:29092` |
| `INVENTORY_GRPC_ADDR` / `INVENTORY_DEADLINE` | `localhost:9088` / `2s` |
| `KEYCLOAK_URL` | `http://localhost:8081` (token and JWKS URLs are derived from it) |
| `EXPECTED_ISSUER` | `http://localhost:8081/realms/quickdrop` |
| `CLIENT_ID` / `CLIENT_SECRET` | `replenishment-service` / local dev secret |

## Metrics

| Metric | Question it answers |
|---|---|
| `replenishment_stock_events_total{outcome}` | Sales counted vs duplicates vs ignored |
| `replenishment_purchase_order_events_total{event}` | Suggestions created, approved, received |
| `replenishment_dead_letters_total` | Anything in the DLQ? (should be 0) |
| `replenishment_outbox_publish_failures_total` | Events stuck because Kafka is down |
| `ktor_http_server_requests_seconds{route,status}` | Buyer API latency |
| `jvm_*` | Heap, GC, threads |
