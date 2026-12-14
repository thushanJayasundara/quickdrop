# courier-service (Go)

Offers each order to the nearest free courier (with the pay and the distance), and follows the
delivery until the customer has it. Used by both order types: grocery (fulfillment `OrderPacked`)
and restaurant (order-service `OrderAccepted`).

## How dispatch works: offers ([ADR 0009](../../docs/adr/0009-offer-based-dispatch.md))

```
OrderPacked / OrderAccepted ──► Redis GEO: free couriers within 5 km, nearest first
   ──► Postgres: offer to the nearest who has not said no (OFFERED, one open offer per courier)
   ──► outbox: CourierOffered ──► courier.dispatch ──► notification-service ──► WebSocket ──► the courier's app

courier taps Accept  ──► courier AVAILABLE → BUSY, order ASSIGNED (version check) ──► CourierAssigned
Decline / 30 s silence / goes offline ──► OfferDeclined ──► offered to the next courier at once
everyone nearby said no ──► the retry job (5 s) starts a new round
```

- **What the courier sees before saying yes:** pay, total km, km to the pickup, km to the customer
  (restaurant orders; grocery orders carry no address yet), pickup name, seconds left.
- **Pay** = `PAY_BASE_CENTS` (300) + `PAY_PER_KM_CENTS` (80) × km of the whole trip, integer cents,
  rounded to the nearest cent. Km are road estimates: straight line × 1.3. The pay offered is kept
  on the delivery (`pay_cents`), so it can be paid exactly as offered.
- **One offer at a time per courier** (unique partial index), only the courier it is offered to can
  answer (403 otherwise), and only before the deadline (410 after).
- `DISPATCH_MODE=AUTO` switches back to assigning the nearest courier at once (below).

### Auto mode (`DISPATCH_MODE=AUTO`)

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
WAITING ──► OFFERED ──► ASSIGNED ──► AT_PICKUP ──► PICKED_UP ──► DELIVERED
   ▲           │
   └─ no / 30 s┘          (auto mode: WAITING ──► ASSIGNED)
WAITING, OFFERED, ASSIGNED, AT_PICKUP ──► CANCELLED (only before pickup)
```

| Event (topic `courier.dispatch`, key = order id) | When |
|---|---|
| `CourierOffered` | the order is offered to `offeredTo`: `payCents`, `toPickupMeters`, `toDropoffMeters`, `tripMeters`, `offerExpiresAt` |
| `OfferDeclined` | `offeredTo` said no: `declineReason` DECLINED, EXPIRED or OFFLINE |
| `CourierAssigned` | a courier accepted (auto mode: was claimed): courier id, distance, ETA, pay |
| `CourierArrived` | the courier tapped "I'm at the store" |
| `DeliveryCompleted` | the customer has the order; the courier is free again |
| `DispatchCancelled` | the order was cancelled before pickup; the courier is free again (`offeredTo` set if it was on offer) |

Rules (unit tested): one delivery per courier at a time; one open offer per courier; only the offered
courier can answer, before the deadline; a courier who said no is not asked again in the same round;
only the assigned courier can move the delivery; no going offline with a bag; no cancel after pickup
(that needs a human).

## Build plan

| Step | What | Status |
|---|---|---|
| K1 | Domain rules and use cases with in-memory adapters, unit tests | done |
| K2 | Postgres (couriers, assignments, pickups, outbox) + Redis GEO, integration tests, parallel-claim test | done |
| K3 | Kafka: consume `fulfillment.orders` (idempotent, DLQ), outbox relay to `courier.dispatch`, live `courier.locations` | done |
| K4 | REST API with Keycloak JWT (COURIER role), retry job, location simulator, metrics | done |
| K5 | Dockerfile, compose, CI, Prometheus/Grafana, gateway route, requests.http | done |
| K6 | Offers: pay + km, one courier at a time, accept/decline/expiry, push via notification-service, rider screen | done |

## REST API (port 8090)

| Route | Who | What |
|---|---|---|
| `POST /api/couriers/me/online` `{"vehicle":"BIKE"}` | COURIER | start a shift (first time = registration) |
| `POST /api/couriers/me/offline` | COURIER | end a shift (409 during a delivery) |
| `PUT /api/couriers/me/location` `{"lat":..,"lng":..}` | COURIER | every few seconds; 204 |
| `GET /api/couriers/me`, `GET /api/couriers/me/assignment` | COURIER | status, position, active delivery |
| `GET /api/couriers/me/offer` | COURIER | the order offered to me (pay, km, `secondsLeft`), or 204 |
| `POST /api/couriers/me/offers/{id}/accept` / `decline` | COURIER | answer an offer (403 not yours, 410 too late or gone) |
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
They use the same use cases as the courier app: cruise while free, answer an offer after a moment
(accept 80 %, decline 20 %, so the demo also shows offers moving on), ride to the store when assigned, tap
"arrived", **wait at the door until fulfillment hands over the bag** (with their courier id), ride to an invented
customer address and deliver. `SIMULATOR_SPEEDUP=5` makes them five times faster than real life.

## Metrics (`GET /metrics`)

`courier_dispatch_total{outcome}` (offered / assigned / waiting), `courier_offer_answers_total{answer}`
(accepted / declined / expired / offline / cancelled), `courier_dispatch_pickup_distance_meters`,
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

## Settings (environment)

| Variable | Default | What |
|---|---|---|
| `DISPATCH_MODE` | `OFFER` | `OFFER`: couriers accept or decline; `AUTO`: assign the nearest at once |
| `OFFER_TTL` | `30s` | time to answer an offer (at least 5 s) |
| `OFFER_EXPIRY_INTERVAL` | `1s` | how often unanswered offers are moved on |
| `PAY_BASE_CENTS` / `PAY_PER_KM_CENTS` | `300` / `80` | courier pay: €3.00 + €0.80 per km |
| `SEARCH_RADIUS_METERS`, `RETRY_INTERVAL`, `MAX_POSITION_AGE` | `5000`, `5s`, `2m` | who is asked, how often waiting orders retry |

## Storage

| Where | What | Why |
|---|---|---|
| Postgres `courier_db` | `couriers` (status, version), `assignments`, `pickups`, `outbox`, `processed_events` | the truth: who is busy, every delivery step |
| Redis `courier:geo:all` / `courier:geo:free` / `courier:seen` | live positions, the free set, last update time | fast nearest search (`GEOSEARCH`), cheap frequent writes |

Safety nets in the schema: `order_id` is unique (one assignment per order); a unique partial index allows only
one active delivery per courier; another allows only one open offer per courier; a CHECK keeps
`status = BUSY` and `assignment_id` in step.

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
`TestParallelOffersNeverGiveACourierTwoOffers`: the same in offer mode: exactly 10 offers, one per courier.
