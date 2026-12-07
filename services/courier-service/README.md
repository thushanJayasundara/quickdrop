# courier-service (Go)

Finds the nearest free courier for an order and follows the delivery until the customer has it.
Used by both order types: grocery (fulfillment `OrderPacked`) and restaurant (later, `OrderAccepted`).

## How dispatch works

```
OrderPacked ──► Redis GEO: free couriers within 5 km, nearest first
            ──► Postgres: claim the first one (courier AVAILABLE → BUSY, version check)
            ──► outbox: CourierAssigned ──► Kafka courier.dispatch
```

- **Redis is a fast hint, Postgres is the truth.** The map can be a few seconds out of date. The claim in
  Postgres decides; if the map was wrong, the courier is skipped and the map is fixed.
- **Two orders, one courier:** both may see the same nearest courier. The version check lets exactly one
  claim win; the other moves on to the next courier. A courier never gets two orders.
- **Nobody free:** the assignment stays `WAITING` and a job retries every few seconds, oldest order first.
- **Stale positions** (older than 2 minutes) are ignored: the phone lost signal or the app was closed.
- **ETA** = straight-line distance × 1.3 (streets are not straight) ÷ vehicle speed (bike 15, scooter 20, car 25 km/h).
- **Location updates** go to Redis only (and a live Kafka stream), never to Postgres: thousands a minute must stay cheap.

## Delivery states

```
WAITING ──► ASSIGNED ──► AT_PICKUP ──► PICKED_UP ──► DELIVERED
   └───────────┴────────────┴──► CANCELLED (only before pickup)
```

| Event (topic `courier.dispatch`, key = order id) | When |
|---|---|
| `CourierAssigned` | a courier was claimed (courier id, distance, ETA) |
| `CourierArrived` | the courier tapped "I'm at the store" |
| `DeliveryCompleted` | the customer has the order; the courier is free again |
| `DispatchCancelled` | the order was cancelled before pickup; the courier is free again |

Rules (unit tested): one delivery per courier at a time; only the assigned courier can move the delivery;
no going offline with a bag; no cancel after pickup (that needs a human).

## Build plan

| Step | What | Status |
|---|---|---|
| K1 | Domain rules and use cases with in-memory adapters, unit tests | done |
| K2 | Postgres (couriers, assignments, pickups, outbox) + Redis GEO, integration tests, parallel-claim test | done |
| K3 | Kafka: consume `fulfillment.orders` (idempotent, DLQ), outbox relay to `courier.dispatch`, live `courier.locations` | done |
| K4 | REST API with Keycloak JWT (COURIER role), retry job, location simulator, metrics | done |
| K5 | Dockerfile, compose, CI, Prometheus/Grafana, gateway route, requests.http | done |

## REST API (port 8090)

| Route | Who | What |
|---|---|---|
| `POST /api/couriers/me/online` `{"vehicle":"BIKE"}` | COURIER | start a shift (first time = registration) |
| `POST /api/couriers/me/offline` | COURIER | end a shift (409 during a delivery) |
| `PUT /api/couriers/me/location` `{"lat":..,"lng":..}` | COURIER | every few seconds; 204 |
| `GET /api/couriers/me`, `GET /api/couriers/me/assignment` | COURIER | status, position, active delivery |
| `POST /api/couriers/me/assignments/{id}/arrived` / `delivered` | COURIER | move the delivery (only your own: 403 otherwise) |
| `GET /api/couriers/orders/{orderId}/assignment` | PICKER, ADMIN | who is coming for this bag, ETA |
| `GET /api/couriers/nearby?lat=&lng=&radius=` | PICKER, ADMIN | free couriers, nearest first |
| `GET /api/couriers/map?lat=&lng=&radius=` | PICKER, ADMIN | every online courier (free and busy) with position, nearest first: the ops live map |
| `GET /api/couriers/stats` | PICKER, ADMIN | available / busy / offline, waiting orders, oldest wait |
| `GET /api/couriers/{id}`, `POST /api/couriers/dispatch` | ADMIN | look up a courier; manual dispatch (202 when nobody is free yet) |

"me" is always the token's subject: a courier never sends their own id, so nobody can act as another courier.

## Simulator (demo)

`SIMULATOR_COURIERS=9` starts nine fake couriers (ids `c0ffee00-0000-4000-8000-00000000000N`), shared out round robin over
the areas in `SIMULATOR_HOMES` (`lat,lng;lat,lng;…`, default: the three demo dark stores in Tikkurila, Kallio and Tapiola),
so every store and the restaurants near it have couriers within the 5 km search radius.
They use the same use cases as the courier app: cruise while free, ride to the store when assigned, tap
"arrived", **wait at the door until fulfillment hands over the bag** (with their courier id), ride to an invented
customer address and deliver. `SIMULATOR_SPEEDUP=5` makes them five times faster than real life.

## Metrics (`GET /metrics`)

`courier_dispatch_total{outcome}` (assigned / waiting), `courier_dispatch_pickup_distance_meters`,
`courier_claims_lost_total{reason}` (conflict / stale_hint), `courier_couriers{status}`, `courier_waiting_orders`,
`courier_oldest_wait_seconds`, `courier_order_events_total{outcome}`, `courier_dead_letters_total`,
`courier_dispatch_events_published_total{event}`, `courier_http_request_duration_seconds{route,code}`.

## Kafka

| Direction | Topic | What |
|---|---|---|
| in | `fulfillment.orders` (group `courier-service`) | `OrderPacked` → dispatch, `OrderHandedOver` → picked up, `OrderCancelled` → release the courier; others ignored |
| in | `restaurant.orders` (group `courier-service`) | `OrderAccepted` → save the restaurant as a pickup (location from the event) and dispatch at once, so the courier rides while the kitchen cooks; `OrderPickedUp` → picked up; `OrderCancelled` → release the courier |
| out | `courier.dispatch` (key = order id) | the events above, through the outbox relay (reliable, in order) |
| out | `courier.locations` (key = courier id) | `CourierLocationUpdated`, sent directly (best effort, async) |
| dead letters | `fulfillment.orders.courier-service.dlq`, `restaurant.orders.courier-service.dlq` | messages retrying cannot fix, with `dlq.error` / `dlq.original` / `dlq.attempts` headers |

- **Idempotent consumer, two layers:** `processed_events` drops an `eventId` seen before, and every use case is
  idempotent by itself (one assignment per order, a second cancel changes nothing). So a crash between
  "handled" and "marked" is harmless.
- **Retry or park?** Database hiccups are retried 3 times (200 ms, doubling). A broken message, an unknown store,
  a bag handed to a different courier, or a cancel after pickup can never succeed by waiting: straight to the DLQ.
- **Why positions skip the outbox:** thousands per minute, each replaced a few seconds later. A database row per
  position would cost a lot and protect nothing.

## Storage

| Where | What | Why |
|---|---|---|
| Postgres `courier_db` | `couriers` (status, version), `assignments`, `pickups`, `outbox`, `processed_events` | the truth: who is busy, every delivery step |
| Redis `courier:geo:all` / `courier:geo:free` / `courier:seen` | live positions, the free set, last update time | fast nearest search (`GEOSEARCH`), cheap frequent writes |

Safety nets in the schema: `order_id` is unique (one assignment per order); a unique partial index allows only
one active delivery per courier; a CHECK keeps `status = BUSY` and `assignment_id` in step.

## Run

```bash
docker compose -f infra/docker-compose.yml --profile apps up -d --build courier-service   # from the repo root
# or locally: SIMULATOR_COURIERS=5 go run ./cmd/courier
```

- `requests.http`: one delivery end to end (stock → order → pick → pack → courier assigned → arrived → hand-over → delivered).
- Through the gateway: `http://localhost:8080/api/couriers/**` (route `courier-service`).
- Grafana (http://localhost:3001) → quickdrop · Global Marts → row **Couriers**.
- CI: `.github/workflows/courier-service.yml`, path filter `services/courier-service/**`.

## Run the tests

```bash
cd services/courier-service
go test ./...                                   # unit tests, no Docker
go test -tags=integration ./...                 # + Postgres and Redis in Docker (Testcontainers)
```

`TestParallelDispatchNeverGivesACourierTwoOrders`: 50 orders packed at the same moment, 10 free couriers,
real Postgres row locks. Exactly 10 orders get a courier, nobody gets two, 40 wait.
