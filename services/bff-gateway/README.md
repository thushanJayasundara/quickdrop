# bff-gateway (Java · Spring Cloud Gateway)

The **backend for frontend**: the only door a browser uses (ADR 0004).

```
browser ──HttpOnly session cookie──▶ bff-gateway :8080 ──Authorization: Bearer <JWT>──▶ the services
                                         │
                               login with Keycloak (code + PKCE),
                               tokens stay on the server
```

- **Why:** a token in the browser (localStorage) can be stolen by any injected script. Here the
  browser only holds a cookie that JavaScript cannot read; the gateway keeps the tokens.
- **The services do not change:** they still validate the JWT themselves (signature, issuer, roles).

## Build plan

| Step | What | Status |
|---|---|---|
| B1 | Login with Keycloak (PKCE), routes with TokenRelay, `/api/me`, 401 JSON for the API, CSRF for the SPA | done |
| B2 | Logout (Keycloak end session), sessions in Redis (Spring Session), rate limiting per user (Redis) | next |
| B3 | Dockerfile, compose, CI, Prometheus/Grafana, a small test page with log in / log out | |

## Routes

| Path | Service |
|---|---|
| `/api/users/**` | user-service :8082 |
| `/api/catalog/**` | catalog-service :8086 |
| `/api/replenishment/**` | replenishment-service :8087 |
| `/api/inventory/**` | inventory-service :8088 |
| `/api/fulfillment/**` | fulfillment-service :8089 |
| `/api/me` | answered by the gateway: who is logged in, with roles |

Every forwarded call gets `Authorization: Bearer <access token>` (refreshed automatically when it
expires after 5 minutes) and loses the `Cookie` header.

## Security rules

- `/api/**` without a session → **401** problem JSON (a single-page app shows "log in");
  any other page → redirect to `/oauth2/authorization/keycloak`.
- Login: authorization code flow **with PKCE** (Keycloak requires it for client `bff-gateway`).
- Roles come from the **access token** (`realm_access.roles`; Keycloak does not put them in the ID token).
- **CSRF:** the browser sends the cookie automatically, also on requests another site triggers.
  So POST/PUT/DELETE need header `X-XSRF-TOKEN` = value of the `XSRF-TOKEN` cookie (readable by
  our page, not by another site). Missing → 403.
- Keycloak has two addresses: `KEYCLOAK_PUBLIC_URL` (where the browser logs in, localhost:8081) and
  `KEYCLOAK_INTERNAL_URL` (where the gateway exchanges the code; `http://keycloak:8080` in Docker).

## Run and test

```bash
mvn verify        # unit tests + GatewayIT (no Keycloak needed: the user is simulated)
mvn spring-boot:run
# then open http://localhost:8080/api/me in the browser → Keycloak login → your name and roles
```
