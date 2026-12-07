# venue-service

Restaurants, their menus, and **who works where**. Kotlin + Ktor, Postgres (plain JDBC + Flyway),
gRPC server for order-service. HTTP **:8084**, gRPC **:9084**.

```
domain/        Venue, MenuItem, Cents, GeoPoint, StaffEmail   (no framework imports)
application/   VenueService (use cases + ownership rule), ports
adapter/in/    web (Ktor REST), grpc (GetMenuQuote, GetMyVenues), auth (Keycloak JWT)
adapter/out/   persistence (Postgres)
```

## Rules worth knowing

| Rule | Where |
|---|---|
| A VENUE user changes **only the restaurants they work at**; ADMIN changes any | `VenueService.manageable`, unit tested |
| Staff are **Keycloak user ids**. A colleague is invited by email; the invite becomes a staff link the first time a VENUE user with that **verified** email logs in (an unverified email, or a customer account, never claims a restaurant) | `VenueService.myVenues`, one SQL transaction in `redeemInvites` |
| A dish costs 0.01–1000.00 €, stored as integer cents | `MenuItem`, `Cents`, a CHECK in SQL |
| Two tablets changing the same dish: the second gets **409, reload** (optimistic locking with a `version` column) | `PostgresVenueRepository.update` |
| A closed restaurant still shows its menu; **order-service** refuses the order | the quote says `open = false` |
| A quote never contains another restaurant's dish, whatever ids are asked for | SQL `WHERE venue_id = ?` |

## API

REST (`/api/venues`, through the gateway at `http://localhost:8080/api/venues/**`):

| Method and path | Roles |
|---|---|
| `GET /api/venues` | anyone logged in (open restaurants first) |
| `GET /api/venues/{id}` | anyone logged in: restaurant + full menu |
| `GET /api/venues/mine` | VENUE (claims pending invites first), ADMIN (all) |
| `POST /api/venues` | ADMIN (starts closed) |
| `PUT /api/venues/{id}/open` `{"open": true}` | its staff, ADMIN |
| `POST /api/venues/{id}/menu` | its staff, ADMIN |
| `PATCH /api/venues/{id}/menu/{itemId}` `{"priceCents": 1390, "available": false}` | its staff, ADMIN |
| `POST /api/venues/{id}/invites` `{"email": "..."}` | its staff, ADMIN |

gRPC (`api/proto/venue/v1/venue.proto`), the caller's token passed on by order-service:

| RPC | For |
|---|---|
| `GetMenuQuote(venue_id, item_ids)` | checkout: the restaurant (open? where?) and the dishes with current price and availability |
| `GetMyVenues()` | kitchen actions: which restaurants the caller works at (taken from the token, never from the request) |

Errors: RFC 9457 problem JSON; 400 bad input, 401 no/invalid token, 403 wrong role or not your
restaurant, 404, 409 changed meanwhile, 422 business rule.

## Demo data

Four fictional restaurants around Tikkurila, a few hundred metres from the Vantaa-1 dark store, so
the same simulated couriers serve both. `venue@quickdrop.dev` is invited to Kuja Burger, Lotus
Noodle House and Pizzeria Sole; Curry Corner belongs to someone else and is closed.

## Run and test

```bash
cd services/venue-service
./gradlew test               # unit: domain, use cases, REST and gRPC in memory (no Docker)
./gradlew integrationTest    # Postgres in Docker (Testcontainers)
./gradlew run                # needs infra up: postgres, keycloak
```

`requests.http` walks through it in IntelliJ: claim the demo restaurants, 86 a dish, try someone
else's restaurant (403), ask for a quote over gRPC.
