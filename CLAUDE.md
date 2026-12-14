# CLAUDE.md

Guidance for Claude Code working in this repository.

## What this project is

`quickdrop` is a portfolio prototype of a delivery platform: restaurant delivery plus grocery dark stores, sharing users and couriers. It targets a **Senior Backend Engineer, Global Marts** role (inventory, purchasing, warehouse, pricing, fulfillment; primary languages Go and Kotlin). Code quality, tests and clear design choices matter more than feature count.

Read first: `README.md`, `docs/architecture.md`, `docs/adr/`.

## Golden rules

1. **Hexagonal in every service.** `domain` has no framework, DB or adapter imports. `application` depends only on `domain` and its port interfaces. Adapters depend inward.
2. **Database per service.** Never read another service's tables. Other services' IDs are plain columns, not foreign keys.
3. **Money is integer cents.** Never float/double for money.
4. **Events:** use the envelope in `docs/architecture.md` §3. Producers write to an `outbox` table in the same transaction. Consumers are idempotent (`processed_events`).
5. **gRPC for "need an answer now", Kafka for "this happened".** Contracts live in `api/proto/*.proto` inside the owning service.
6. **Security:** every service validates the Keycloak JWT itself. Ownership checks live in the application core and are unit tested.
7. **Tests with every change:** unit tests for domain + use cases (no Docker), integration tests for adapters with Testcontainers. Integration tests sign their own JWTs; they never need a running Keycloak.
8. **No shared code libraries between services.** Copy small things; share contracts, not code.
9. Keep services independent: own build file, Dockerfile, CI workflow with a path filter.

## Repository layout

```
services/<name>/        one folder per service (own build, Dockerfile, tests)
frontend/               React + Vite + TypeScript
infra/                  docker-compose, Postgres init, Keycloak realm, observability configs
docs/                   architecture.md, adr/
.github/workflows/      one workflow per service, path-filtered
e2e/                    Playwright end-to-end tests against the running stack
```

## Commands

```bash
docker compose -f infra/docker-compose.yml up -d          # infrastructure
cd services/user-service && mvn verify                     # Java: unit + integration (needs Docker)
cd services/<go-service> && go test ./... && go test -tags=integration ./test/...   # Go
cd services/<kotlin-service> && ./gradlew check             # Kotlin
```

## Language conventions

**Java (Spring Boot 3, Java 21, Maven):** package `com.quickdrop.<service>`; layout `domain / application/port/in / application/port/out / application/service / adapter/in/web / adapter/out/persistence / config`. Application services have no Spring annotations; wire them in `config`. Flyway for migrations. ArchUnit test enforces layering. `*Test` = unit (surefire), `*IT` = integration (failsafe). Use `user-service` as the reference implementation.

**Go (1.24):** module `github.com/thushanJayasundara/quickdrop/services/<name>`; layout `cmd/<name>/main.go`, `internal/{domain,app,ports}`, `internal/adapters/{in,out}/...`. Use `pgx` for Postgres, `segmentio/kafka-go` or `franz-go` for Kafka, `google.golang.org/grpc`, `log/slog` JSON logs, OpenTelemetry SDK. Errors wrapped with `%w`; context passed everywhere; no globals. Integration tests behind the `integration` build tag with `testcontainers-go`.

**Kotlin (Ktor, Gradle Kotlin DSL, JDK 21):** package `com.quickdrop.<service>`; same layout as Java; Koin for DI; Exposed or plain JDBC with Flyway; `grpc-kotlin` for gRPC; JUnit 5 + MockK; Ktor `testApplication` + Testcontainers for integration.

## Build order (roadmap)

Done:
- [x] Docs, ADRs, infra (docker-compose, Keycloak realm, observability)
- [x] `user-service` (Java): reference implementation of the conventions
- [x] `inventory-service` (Go): reference implementation for Go services (see its README)
- [x] `fulfillment-service` (Go): orders and picking; reference for a gRPC client between services (see its README)
- [x] `replenishment-service` (Kotlin): reference for Kotlin services, Kafka consumers and service accounts (see its README)
- [x] `catalog-service` (Kotlin): prices, campaigns, near-expiry markdowns; reference for a Kotlin gRPC server (see its README)
- [x] `courier-service` (Go): nearest free courier via Redis GEO, claim with optimistic locking in Postgres, Kafka in/out with DLQ, simulator (see its README)
- [x] `notification-service` (Java): Kafka → order picture in Redis → WebSocket, JWT handshake, per-order access, pub/sub fan-out (see its README)
- [x] `bff-gateway` (Java): Keycloak login (PKCE), HttpOnly session in Redis, TokenRelay, CSRF, per-user rate limit, demo page at http://localhost:8080 (see its README)
- [x] `venue-service` (Kotlin): restaurants, menus, staff invites; gRPC `GetMenuQuote` / `GetMyVenues` (see its README)
- [x] `order-service` (Kotlin): restaurant orders, server-side pricing via venue gRPC, outbox → `restaurant.orders`, consumes `courier.dispatch` (see its README)
- [x] `frontend` (React + Vite + TS): customer shop with live tracking, restaurants and restaurant order tracking, kitchen screen, picker screen, store ops dashboard with the live courier map; nginx image on :3000 (see its README)
- [x] `e2e/`: Playwright tests against the running stack: grocery (shop → picker → courier) and restaurant (menu → kitchen → courier) flows (see its README)
- [x] Demo data: 3 dark stores (Tikkurila, Kallio, Tapiola), 42 products, 8 restaurants; migrations generated by `infra/seed/generate.py`, stock via `npm run seed` in `e2e/` (see `infra/seed/README.md`)
- [x] Offer-based dispatch (ADR 0009): courier-service offers each order to one courier at a time with pay (integer cents) and km, 30 s to accept or decline; notification-service pushes offers (`watch-offers`); rider screen `/rider` in the frontend

Next, in this order (the Go marts services matter most for the target role):
1. `bff-gateway` (Java): Spring Cloud Gateway + Spring Security OAuth2 Client against Keycloak client `bff-gateway`; HttpOnly session cookie; TokenRelay filter; routes `/api/users/**` → user-service etc.; Redis rate limiter.
2. `inventory-service` (Go): stock_items, stock_lots, stock_movements ledger, shelf_locations, reservations with TTL; gRPC `ReserveStock / CommitReservation / ReleaseReservation / GetPickLocations / GetStockLevels / ReceiveStock`; atomic reserve SQL (see architecture §5); expiry scan emitting `LotNearExpiry`; outbox relay; concurrency test proving no overselling under parallel reservations.
3. `fulfillment-service` (Go): orders, pick tasks sorted by `walk_sequence`, short picks, pack → commit reservation; SSE endpoint for live status; consumes nothing at first.
4. `catalog-service` (Kotlin): products, store prices, markdown rules; gRPC `GetPrices`; consumes `LotNearExpiry`, emits `PriceChanged`.
5. `replenishment-service` (Kotlin): consumes `StockCommitted` → MongoDB `daily_sales`; moving average + simple exponential smoothing forecast; reorder point = avg daily demand × lead time + safety stock; purchase orders rounded up to pack size; forecast logic fully unit tested.
6. `courier-service` (Go): Redis GEO positions, nearest free courier for `OrderPacked` and restaurant `OrderAccepted`, location simulator.
7. `venue-service`, `order-service` (Kotlin): restaurant side.
8. `notification-service` (Java): Kafka → WebSocket, JWT-checked subscription per order.
9. `frontend`: customer shop, restaurant view, picker screen, store ops dashboard, live map (Leaflet + OpenStreetMap).
10. Playwright end-to-end test, seed data (Helsinki stores and products), demo video.

## Definition of done for a service

- Hexagonal layout, domain free of framework imports
- Unit tests for every domain rule and use case
- Integration tests for each adapter (Testcontainers)
- Flyway / SQL migrations, Dockerfile, service entry in `infra/docker-compose.yml` under the `apps` profile
- GitHub Actions workflow with a path filter
- OpenAPI or `.proto` contract, health endpoint, OpenTelemetry traces + metrics
- Short `README.md` in the service folder
