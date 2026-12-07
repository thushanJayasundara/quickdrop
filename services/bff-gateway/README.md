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
| B2 | Logout (Keycloak end session), sessions in Redis (Spring Session), rate limiting per user (Redis) | done |
| B3 | Dockerfile, compose, CI, Prometheus/Grafana, a small test page with log in / log out | done |

## Routes

| Path | Service |
|---|---|
| `/api/users/**` | user-service :8082 |
| `/api/catalog/**` | catalog-service :8086 |
| `/api/replenishment/**` | replenishment-service :8087 |
| `/api/inventory/**` | inventory-service :8088 |
| `/api/fulfillment/**` | fulfillment-service :8089 |
| `/api/couriers/**` | courier-service :8090 |
| `/ws/tracking` (WebSocket) | notification-service :8091 |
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

## Sessions, logout, rate limits (B2)

- **Sessions in Redis** (Spring Session, key prefix `quickdrop:bff:session`), and the user's Keycloak
  tokens are stored **in the session** (`WebSessionServerOAuth2AuthorizedClientRepository`). So any
  gateway instance can serve any user, and a restart logs nobody out. Cookie `QD_SESSION`:
  HttpOnly, SameSite=Lax, Secure behind HTTPS (`COOKIE_SECURE=true`), 30 min idle like Keycloak.
- **Logout:** `POST /logout` (CSRF protected, or any site could log users out). Deletes the session,
  then ends the Keycloak session too (otherwise "log in" would let the user straight back in).
  Browser form → 302 to Keycloak; `Accept: application/json` → `{"logoutUrl": …}` for a SPA.
- **Rate limit per user:** token bucket in Redis, `RATE_LIMIT_PER_SECOND` 20 / `RATE_LIMIT_BURST` 40.
  Over the limit → **429**; headers `X-RateLimit-Remaining` etc. Per user, not per IP: a store's
  phones share one IP. If Redis is down, the limiter lets requests through (fails open).

## Demo page and observability (B3)

- **Demo page:** `http://localhost:8080/` (public; `src/main/resources/static/index.html`). Buttons: Log in, Log out,
  Who am I, Milk price (catalog), Place an order (fulfillment, CUSTOMER role), and a 60-request burst that shows 429s.
  The page has no token and no JavaScript auth library: just the session cookie and the `X-XSRF-TOKEN` header.
- **Docker:** `bff-gateway` in `infra/docker-compose.yml` (profile `apps`, port 8080). The browser uses Keycloak on
  `localhost:8081`; the gateway fetches tokens over `keycloak:8080`. Keycloak's fixed hostname keeps the issuer the same.
- **Metrics:** `/actuator/prometheus`, Prometheus job `bff-gateway`. Grafana "BFF gateway" row: requests by route and
  status, p95 per route, and 401 / 403 / 429 rejections (stopped at the gateway, never reach a service).
- **CI:** `.github/workflows/bff-gateway.yml`, path filter `services/bff-gateway/**`.

## Run and test

```bash
mvn verify        # unit tests + GatewayIT + RateLimitIT (Docker for Redis; no Keycloak: users are simulated)
mvn spring-boot:run   # needs Redis from infra/docker-compose (localhost:6379)
# then open http://localhost:8080 → Log in → Who am I / Milk price / Place an order

# or everything in Docker (from the repo root):
docker compose -f infra/docker-compose.yml --profile apps up -d --build
```
