# inventory-service

Stock for dark stores: what is on the shelf, what is promised to orders, what expires soon.
Go, hexagonal architecture, PostgreSQL, gRPC, REST, Kafka (transactional outbox).

## What it guarantees

| Guarantee | How |
|---|---|
| **Never oversell**, even with many parallel orders | One conditional `UPDATE ... WHERE on_hand - reserved >= qty`; the row decides, the loser matches 0 rows |
| **All or nothing** for multi-product orders | One transaction per reservation; any short line rolls everything back |
| **No deadlocks** between orders | Every transaction touches products in the same (sorted) order |
| **Safe retries** | `order_id` is unique; a retried `ReserveStock` returns the existing reservation |
| **Forgotten orders don't lock stock** | Reservations expire (default 15 min); a job releases them |
| **A slow picker can still pack** | Committing an expired reservation takes the items from free stock; refused (never steals) if another order has them now |
| **Oldest stock leaves first** | FEFO lot picking (first expired, first out) |
| **Every change is explainable** | Append-only ledger (`stock_movements`): on hand = sum of movements |
| **No lost or invented events** | Transactional outbox → relay → Kafka (at-least-once, consumers dedupe by `eventId`) |

## Layout

```
cmd/inventory/main.go          wiring, config, graceful shutdown
api/proto/inventory/v1/        gRPC contract; gen/ holds the generated code
internal/domain/               StockItem, Reservation, Lot, Movement: rules only, standard library only
internal/app/                  use cases + ports (StockRepository)
internal/adapters/in/          grpcserver, httpapi, scheduler (timeout job), auth (JWT)
internal/adapters/out/         postgres (pgx), memory (test fake), kafka (publisher)
internal/outbox/               relay: outbox table -> Kafka
internal/telemetry/            Prometheus metrics
migrations/                    SQL schema, embedded in the binary (goose)
```

## APIs

**gRPC** (port 9088, for other services; needs `authorization: Bearer <token>`)

| RPC | Roles | Errors |
|---|---|---|
| `ReserveStock` | any valid user | `FAILED_PRECONDITION` not enough stock, `INVALID_ARGUMENT`, `NOT_FOUND` unknown store |
| `CommitReservation` | any valid user | `FAILED_PRECONDITION` released, or expired and the stock is no longer free; `NOT_FOUND` |
| `ReleaseReservation` | any valid user | `FAILED_PRECONDITION` already committed |
| `GetStockLevels` | any valid user | `INVALID_ARGUMENT` |
| `ReceiveStock` | ADMIN | `INVALID_ARGUMENT`, `NOT_FOUND` |

Health (`grpc.health.v1`) and reflection are open, so `grpcurl -plaintext localhost:9088 list` works.

**REST** (port 8088, for the store ops dashboard)

| Method | Path | Roles |
|---|---|---|
| GET | `/api/inventory/stores/{storeId}/stock?productId=...` | ADMIN, PICKER |
| GET | `/api/inventory/stores/{storeId}/lots?expiringWithinDays=3` | ADMIN, PICKER (read only: lots with stock that expire within N store days, expired ones included, `daysLeft` < 0) |
| POST | `/api/inventory/stores/{storeId}/deliveries` | ADMIN |
| GET | `/api/inventory/orders/{orderId}/reservation` | ADMIN, PICKER |
| GET | `/healthz` | public |
| GET | `/metrics` | public (Prometheus) |

**Kafka** topic `inventory.stock`, key `storeId:productId`:
`StockReceived`, `StockReserved`, `StockCommitted`, `StockReleased`.

## Configuration

| Env var | Default |
|---|---|
| `DATABASE_URL` | `postgres://quickdrop:quickdrop@localhost:5432/inventory_db?sslmode=disable` |
| `GRPC_PORT` / `HTTP_PORT` | `9088` / `8088` |
| `KAFKA_BROKERS` | `localhost:29092` |
| `RESERVATION_TTL` | `15m` |
| `EXPIRY_INTERVAL` / `OUTBOX_INTERVAL` | `30s` / `1s` |
| `NEAR_EXPIRY_INTERVAL` / `NEAR_EXPIRY_DAYS` / `STORE_TIMEZONE` | `5m` / `3` / `Europe/Helsinki` |
| `AUTH_ENABLED` | `true` |
| `JWKS_URL` | `http://localhost:8081/realms/quickdrop/protocol/openid-connect/certs` |
| `EXPECTED_ISSUER` | `http://localhost:8081/realms/quickdrop` |

## Metrics

`inventory_grpc_request_duration_seconds{method,code}`, `inventory_reservations_total{result}`,
`inventory_reservations_expired_total`, `inventory_outbox_published_total`,
`inventory_outbox_publish_failures_total`, plus Go runtime metrics.

## Run and test

```bash
docker compose -f ../../infra/docker-compose.yml up -d   # Postgres, Kafka, Keycloak
make run                       # start the service
make test                      # unit tests (no Docker)
make it                        # + integration tests against real Postgres
make proto                     # regenerate gRPC code after editing the .proto
```

Try it: `requests.http` (IntelliJ) for REST, or grpcurl:

```bash
TOKEN=$(curl -s -X POST http://localhost:8081/realms/quickdrop/protocol/openid-connect/token \
  -d grant_type=password -d client_id=quickdrop-dev-cli \
  -d username=admin@quickdrop.dev -d password=password | jq -r .access_token)

grpcurl -plaintext -H "authorization: Bearer $TOKEN" -d '{
  "store_id": "11111111-1111-1111-1111-111111111111",
  "product_ids": ["22222222-2222-2222-2222-222222222222"]
}' localhost:9088 inventory.v1.InventoryService/GetStockLevels
```

## Next steps

Lot expiry scan emitting `LotNearExpiry` (for catalog markdowns), stock adjustments (damage, counts),
OpenTelemetry tracing, Kubernetes manifests.
