# quickdrop

An event-driven delivery platform: **restaurant delivery** and **grocery dark stores** on one shared platform.
Built as a production-style prototype with Go, Kotlin and Java microservices, Kafka, gRPC, Keycloak and React.

> Status: work in progress. See the [roadmap](#roadmap) for what is built and what is next.

## What it does

- **Customers** order food from restaurants or groceries from a dark store, then track the courier live.
- **Dark store staff** pick orders on a picker screen that sorts items by walking route.
- **The store system** forecasts demand, suggests reorders, creates purchase orders and marks down items close to expiry.
- **Couriers** are shared: one courier pool serves both restaurant and grocery orders.

## Architecture at a glance

```
                     React app (customer shop, restaurant, picker, store ops)
                                         │
                         bff-gateway (Spring Cloud Gateway + Spring Security) ── Keycloak
                                         │
   ┌──────────────── Platform ───────────┬──────── Restaurant delivery ──────┐
   │ user-service (Java)                 │ venue-service (Kotlin)            │
   │ notification-service (Java)         │ order-service (Kotlin)            │
   ├──────────────── Marts (dark store) ─┼──────── Logistics (shared) ───────┤
   │ inventory-service (Go)              │ courier-service (Go)              │
   │ fulfillment-service (Go)            │                                   │
   │ catalog-service (Kotlin)            │                                   │
   │ replenishment-service (Kotlin)      │                                   │
   └─────────────────────────────────────┴───────────────────────────────────┘
                                         │
                 Kafka (events)  ·  gRPC (direct calls)  ·  OpenTelemetry
```

| Choice | Why |
|---|---|
| **Microservices, database per service** | Each service owns its data and can be built, tested and deployed alone |
| **Hexagonal architecture inside every service** | Business rules have no framework or database code, so they are easy to unit test |
| **Kafka for events, gRPC for direct calls** | gRPC when the caller needs an answer now ("is there stock?"), Kafka for "this happened" |
| **Transactional outbox** | A row and its event are saved in one transaction, so data and events never drift apart |
| **Keycloak + BFF** | Keycloak issues JWTs; the browser only holds an HttpOnly cookie; every service checks the JWT itself |
| **No Eureka / Zuul** | Docker and Kubernetes DNS already do discovery for every language; Zuul is deprecated |
| **Monorepo** | One link, one `docker compose up`; each service still has its own build, tests and CI path filter |

Full details: [docs/architecture.md](docs/architecture.md) and the decision records in [docs/adr](docs/adr).

## Services

| Service | Language | Port | Store | Status |
|---|---|---|---|---|
| bff-gateway | Java · Spring Cloud Gateway | 8080 | Redis (rate limit) | planned |
| user-service | Java · Spring Boot | 8082 | Postgres `user_db` | **built** |
| notification-service | Java · Spring Boot | 8083 | — | planned |
| venue-service | Kotlin · Ktor | 8084 | Postgres `venue_db` | planned |
| order-service | Kotlin · Ktor | 8085 | Postgres `order_db` | planned |
| catalog-service | Kotlin · Ktor | 8086 / gRPC 9086 | Postgres `catalog_db` | planned |
| replenishment-service | Kotlin · Ktor | 8087 | Postgres `replenishment_db` | **built** |
| inventory-service | Go | 8088 / gRPC 9088 | Postgres `inventory_db` | **built** |
| fulfillment-service | Go | 8089 | Postgres `fulfillment_db` | **built** |
| courier-service | Go | 8090 | Postgres `courier_db` + Redis GEO | planned |
| frontend | React · Vite · TypeScript | 3000 | — | planned |

## Run it locally

Requirements: Docker Desktop, Java 21, Maven 3.9+ (Go 1.24 and Node 22 for later services).

```bash
# 1. Start infrastructure (Postgres, Kafka, Redis, MongoDB, Keycloak, observability)
docker compose -f infra/docker-compose.yml up -d

# 2. Run user-service
cd services/user-service
mvn spring-boot:run
```

| Tool | URL | Login |
|---|---|---|
| Keycloak admin | http://localhost:8081 | `admin` / `admin` |
| Grafana | http://localhost:3001 | `admin` / `admin` |
| Prometheus | http://localhost:9090 | — |
| Kafka UI | http://localhost:8095 | — |

Demo users (realm `quickdrop`, all with password `password`, **local development only**):
`customer@quickdrop.dev`, `venue@quickdrop.dev`, `picker@quickdrop.dev`, `courier@quickdrop.dev`, `admin@quickdrop.dev`.

Get a token for testing:

```bash
curl -s -X POST http://localhost:8081/realms/quickdrop/protocol/openid-connect/token \
  -d grant_type=password -d client_id=quickdrop-dev-cli \
  -d username=customer@quickdrop.dev -d password=password | jq -r .access_token
```

## Testing

Every service has two levels of tests:

- **Unit tests** cover the domain and use cases only. No Docker, no database, they run in seconds.
- **Integration tests** cover each adapter against real Postgres / Kafka / Redis started by **Testcontainers**.

```bash
cd services/user-service
mvn test      # unit tests
mvn verify    # unit + integration tests (needs Docker)
```

GitHub Actions runs each service's tests only when that service's folder changes.

## Roadmap

- [x] Design: services, databases, events, security, testing
- [x] Local infrastructure (docker-compose, Keycloak realm, observability)
- [x] **user-service** (Java): profiles, addresses, staff workplace link
- [ ] bff-gateway (Java): login, routing, cookie → JWT
- [x] **inventory-service** (Go): stock, atomic reservations, FEFO lots, ledger, gRPC + REST, outbox → Kafka, timeout job, JWT, metrics
- [x] **fulfillment-service** (Go): orders, pick lists in walking order, short picks, packing; gRPC client to inventory (deadlines, retries), optimistic locking, outbox → Kafka, JWT, metrics
- [ ] catalog-service (Kotlin): products, prices, markdowns
- [x] **replenishment-service** (Kotlin): forecasting, safety stock, reorder points, purchase orders; Kafka consumer (idempotent, DLQ), gRPC with a service account, Ktor REST, outbox → Kafka, metrics
- [ ] courier-service (Go): live locations, nearest-courier dispatch
- [ ] venue-service + order-service (Kotlin): restaurant delivery
- [ ] notification-service (Java): live updates to the browser
- [ ] React app: customer shop, restaurant view, picker screen, store ops dashboard, live map
- [ ] One end-to-end test (Playwright), demo video

### Next steps beyond the prototype

Kubernetes manifests (Helm), mTLS between services, Kafka → Snowflake for analytics, real payments.

## License

MIT
