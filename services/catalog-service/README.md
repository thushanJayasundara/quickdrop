# catalog-service (Kotlin · Ktor)

Products, the price of each product in each store, campaigns and automatic near-expiry markdowns.
It answers "what does this cost right now?" for other services (gRPC `GetPrices`) and tells
everyone when a price moves (`PriceChanged` on `catalog.prices`).

Ports: HTTP **8086**, gRPC **9086** (see `docs/architecture.md`).

## Pricing rules (the domain, C1)

```
base 2.49 €  ───────────────────────┐
campaign "Weekend" −20 % → 1.99 €  ─┼──▶  lowest wins → 1.74 € (markdown)
markdown −30 % (lot near expiry) → 1.74 € ─┘
```

| Rule | Where |
|---|---|
| Money is a `Cents` value class (a `Long` at runtime), never a Double | `Cents.kt` |
| Percent off rounds **down** to the cent (1.393 € → 1.39 €) | `Cents.percentOff` |
| **Lowest price wins, discounts never stack.** Tie → base, then campaign, then markdown, so the label is stable | `PriceCalculator` |
| Never below 1 cent; any single discount at most 90 % | `PriceCalculator`, `Discount`, `MarkdownRule` |
| Campaign window is half-open `[startsAt, endsAt)`; `storeId = null` means every store | `Campaign` |
| Markdown rules are tiered per category ("≤ 2 days −30 %, last day −50 %"), deepest match wins | `MarkdownPolicy` |
| A markdown lasts until the end of the lot's best-before day in the store's time zone; expired lots get none | `MarkdownPolicy.markdownFor` |
| One markdown per lot; a repeated or shallower event changes nothing (Kafka redelivers) | `StorePrice.addMarkdown` |
| Every change returns a new copy with `version + 1`; nothing changed → same object, no event | `StorePrice` |
| `PriceChange` (→ history row + `PriceChanged` event) only when the **selling** price moves | `StorePrice.recompute` |
| "Was" price on a sale = lowest price of the previous 30 days (EU Omnibus Directive) | `ReferencePrice` |

**Simplification:** a markdown lowers the price of the product in that store, not of the single
lot. A real store prints a markdown label on the item instead. Good enough to show the loop
inventory → `LotNearExpiry` → catalog → `PriceChanged`.

## Use cases and storage (C2)

```
 buyer / Kafka / scheduler
          │
   CatalogService (application, plain Kotlin)
          │  load StorePrice → domain decides → save
          ▼
 ONE transaction per shelf price:
   store_prices (version check) + store_markdowns + price_history + outbox
```

| Use case | Notes |
|---|---|
| `createProduct`, `product`, `products` | SKU unique (database index → `DuplicateSkuException`) |
| `setBasePrice` | first price creates the shelf price; a buyer who loses a race gets `ConcurrentChangeException` (409), no retry |
| `createCampaign` | saves the campaign, then reprices every store that sells the product (one transaction per store) |
| `applyMarkdown(LotNearExpiry)` | rule lookup by category; ignored if no rule / expired lot / store does not sell it; retried up to 3 times on a lost race |
| `reprice`, `repriceProduct` | for the C3 scheduler: campaign start/end, markdown expiry |
| `price`, `prices`, `history` | `prices` leaves out unknown products (for gRPC `GetPrices`); a campaign price gets the EU `wasPrice` |
| markdown rules | list, upsert, delete; categories are stored lowercase |

Tables (Flyway `V1__init.sql`): `products`, `store_prices` (+ `version`), `store_markdowns`, `campaigns`
(CHECK: exactly one of percent / fixed price), `markdown_rules`, `price_history` (append-only),
`outbox` (with `seq` from the start), `processed_events` (for C3).

`PriceChanged` goes to the outbox only when the **selling** price moves, keyed `storeId:productId`:

```json
{ "storeId": "…", "productId": "…", "oldPriceCents": 249, "newPriceCents": 174,
  "basePriceCents": 249, "source": "MARKDOWN", "label": "markdown −30 % (near expiry)",
  "changedAt": "2026-12-06T10:00:00Z" }
```

## Events and time (C3)

```
inventory-service                         catalog-service
 near-expiry job (every 5 min)             InventoryEventHandler
   lots with stock, ≤ 3 store days left      LotNearExpiry → onLotNearExpiry → markdown
   → LotNearExpiry ──▶ inventory.stock ──▶   other stock events → ignored
   (once per lot per store day)              broken JSON → inventory.stock.catalog-service.dlq

                                           RepricingJob (every 30 s, window (watermark, now])
                                             campaign started / ended → reprice product in every store
                                             markdown ran out (end of best-before day) → reprice shelf

                                           OutboxRelay (every 1 s) ──▶ catalog.prices (PriceChanged)
```

- **Consumer:** at least once (commit after handling), 3 tries with backoff, then a DLQ named per
  consumer group (`inventory.stock.catalog-service.dlq`) so replenishment's poison and ours never mix.
- **Duplicates:** `processed_events` skips a redelivered event early. The id is written after the
  markdown is saved (not in the same transaction): a crash in between only repeats harmless work,
  because the domain keeps one markdown per lot.
- **Scheduler watermark** lives in memory. At startup it looks back 24 h, so changes missed while
  the service was down are caught up. A failed tick keeps the watermark and tries the same window again.
- **Unknown product** in a LotNearExpiry (inventory stocks something the catalog does not know): logged and skipped, not an error.

| Variable | Default |
|---|---|
| `DATABASE_URL` / `DATABASE_USER` / `DATABASE_PASSWORD` | `jdbc:postgresql://localhost:5432/catalog_db` / `quickdrop` / `quickdrop` |
| `KAFKA_BROKERS` | `localhost:29092` |
| `STORE_TIMEZONE` | `Europe/Helsinki` (what "today" means for a best-before date) |
| `REPRICING_INTERVAL` | `30s` |
| `HTTP_PORT` / `GRPC_PORT` | `8086` / `9086` |
| `KEYCLOAK_URL` / `JWKS_URL` / `EXPECTED_ISSUER` | `http://localhost:8081` / `$KEYCLOAK_URL/realms/quickdrop/protocol/openid-connect/certs` / `http://localhost:8081/realms/quickdrop` |

Run locally (infrastructure from `infra/docker-compose.yml` must be up): `./gradlew run`.

## APIs (C4)

Every call needs a Keycloak token (`Authorization: Bearer …`). One verifier is shared by REST and gRPC.

**gRPC `:9086`**, contract in `api/proto/catalog/v1/catalog.proto` (other services copy it):

| Method | Who | Notes |
|---|---|---|
| `GetPrices(store_id, product_ids)` | any valid token | price, base price, source, label, name, SKU, optional `was_price_cents`; unknown products left out; max 200 ids |

Health (`grpc.health.v1`) and reflection need no token.

**REST `:8086`** (errors as `application/problem+json`):

| Method and path | Roles |
|---|---|
| `POST /api/catalog/products` | ADMIN |
| `GET /api/catalog/products[?category=]`, `GET /api/catalog/products/{id}` | ADMIN, PICKER, CUSTOMER |
| `GET /api/catalog/stores/{storeId}/products/{productId}/price` | ADMIN, PICKER, CUSTOMER |
| `PUT /api/catalog/stores/{storeId}/products/{productId}/price` `{"basePriceCents":249}` | ADMIN |
| `GET …/price/history[?limit=]` | ADMIN, PICKER |
| `POST /api/catalog/campaigns` (`percentOff` **or** `fixedPriceCents`, ISO times) | ADMIN |
| `GET /api/catalog/campaigns/{id}` | ADMIN, PICKER |
| `GET /api/catalog/markdown-rules` | ADMIN, PICKER |
| `PUT /api/catalog/markdown-rules/{category}/{days}` `{"discountPercent":30}`, `DELETE …` | ADMIN |
| `GET /healthz` | public |

Status codes: 400 bad input, 401 no/invalid token, 403 wrong role, 404 not found,
409 lost race or duplicate SKU, 422 business rule (zero price, > 90 % off, ends before it starts).

## Run, demo and watch (C5)

```bash
# everything in Docker
docker compose -f infra/docker-compose.yml --profile apps up -d --build catalog-service
# or locally (infra up), with Java 21
export JAVA_HOME=$(/usr/libexec/java_home -v 21) && ./gradlew run
```

- **Demo:** `requests.http`, top to bottom. The milk markdown appears about 15 s after the delivery
  (inventory's `NEAR_EXPIRY_INTERVAL` is 15s in compose). Step 14 calls gRPC `GetPrices`.
- **Metrics** (`GET /metrics`, Prometheus job `catalog-service`, Grafana row "Catalog"):
  `catalog_inventory_events_total{outcome}`, `catalog_price_events_total`, `catalog_repriced_total`,
  `catalog_dead_letters_total`, `catalog_outbox_publish_failures_total`,
  `catalog_grpc_server_seconds{method,code}` (rejected calls too), `ktor_http_server_requests_seconds{route}`.
- **Seed** (`V2__demo_data.sql`): milk `2222…` at 2.49 € in Vantaa-1 `1111…`, dairy rules −30 % / −50 %.
- **Kafka topics:** auto-create is off; `infra/kafka/create-topics.sh` also creates
  `inventory.stock.catalog-service.dlq`. On an existing setup run `docker compose -f infra/docker-compose.yml up kafka-init` once.
- **CI:** `.github/workflows/catalog-service.yml` (path filter), runs `./gradlew check` and builds the image.

## Build plan

| Step | What | Status |
|---|---|---|
| C1 | Domain: money, products, campaigns, markdown policy, store price, reference price + unit tests | done |
| C2 | Use cases, Postgres (JDBC + Flyway), price history, outbox for `PriceChanged`, Testcontainers | done |
| C3 | Outbox relay to `catalog.prices`; Kafka consumer for `LotNearExpiry` (idempotent, DLQ); repricing scheduler for campaign start/end and markdown expiry; inventory-service starts emitting `LotNearExpiry` | done |
| C4 | gRPC `GetPrices` server (JWT checked), Ktor REST API for buyers (prices, campaigns, rules) | done |
| C5 | Metrics, Dockerfile, CI, compose entry, Prometheus job, `requests.http` demo | done |

## Run the tests

Gradle must run on Java 21 (the Kotlin 2.1 plugin cannot read the version string of Java 25):

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)   # macOS, once per terminal
./gradlew test               # unit tests, no Docker
./gradlew check              # + integration tests (Testcontainers, Docker needed)
```
