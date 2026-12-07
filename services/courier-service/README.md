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
| K3 | Kafka: consume `fulfillment.orders` (idempotent, DLQ), outbox relay to `courier.dispatch`, live `courier.locations` | next |
| K4 | REST API with Keycloak JWT (COURIER role), retry job, location simulator, metrics | |
| K5 | Dockerfile, compose, CI, Prometheus/Grafana, gateway route, requests.http | |

## Storage

| Where | What | Why |
|---|---|---|
| Postgres `courier_db` | `couriers` (status, version), `assignments`, `pickups`, `outbox`, `processed_events` | the truth: who is busy, every delivery step |
| Redis `courier:geo:all` / `courier:geo:free` / `courier:seen` | live positions, the free set, last update time | fast nearest search (`GEOSEARCH`), cheap frequent writes |

Safety nets in the schema: `order_id` is unique (one assignment per order); a unique partial index allows only
one active delivery per courier; a CHECK keeps `status = BUSY` and `assignment_id` in step.

## Run the tests

```bash
cd services/courier-service
go test ./...                                   # unit tests, no Docker
go test -tags=integration ./...                 # + Postgres and Redis in Docker (Testcontainers)
```

`TestParallelDispatchNeverGivesACourierTwoOrders`: 50 orders packed at the same moment, 10 free couriers,
real Postgres row locks. Exactly 10 orders get a courier, nobody gets two, 40 wait.
