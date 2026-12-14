# frontend (React + Vite + TypeScript)

The quickdrop web app: one page for customers, pickers and store staff. It talks **only** to its own origin;
the BFF gateway does the login, keeps the tokens and forwards calls to the services.

```
browser ──► localhost:3000 (this app)
              ├─ /src, /assets ...........  the React app
              └─ /api, /oauth2, /login,  ─►  bff-gateway :8080 ─► services
                 /logout, /ws (WebSocket)
```

- **No tokens in the browser.** An HttpOnly session cookie identifies the user; the gateway adds the
  Keycloak access token when it forwards a call. A script injected into the page cannot steal a token.
- **CSRF:** every change sends the `XSRF-TOKEN` cookie back as `X-XSRF-TOKEN` (`src/api/client.ts`).
- **Roles shape the screens** (`src/app/navigation.ts`), but security stays in the services: every call is
  checked again there.
- **Server state** with TanStack Query (caching, refetch); routing with React Router.

## Screens

| Screen | Roles | Step |
|---|---|---|
| Home: login, the screens of your role | everyone | U1 done |
| Shop: products with live prices, cart, checkout, live order tracking | CUSTOMER, ADMIN | U2 done |
| Picker: queue, pick list in walking order, short picks, pack, hand over | PICKER, ADMIN | U3 done |
| Store ops: stock and expiry, couriers on a live map (Leaflet + OpenStreetMap), waiting orders | PICKER, ADMIN | U4 done |
| Restaurants: list, menu by category, cart, server price preview with delivery fee, order page with steps (polls every 3 s) | CUSTOMER, ADMIN | R4 done |
| Kitchen: open/close, New → Preparing → Ready columns, reject with a reason, hand over once the courier is at the door, sold-out switches | VENUE, ADMIN | R4 done |
| Rider: go online (vehicle), share position (GPS or a demo area), order offers pushed live with pay, km and a countdown, accept/decline, then at pickup → delivered | COURIER | K6 done |

## Build plan

| Step | What | Status |
|---|---|---|
| U1 | Vite + React + TS app shell, BFF login/logout, CSRF-aware API client, role-based navigation, tests, CI | done |
| U2 | Shop: catalog with prices, cart, checkout, live tracking over WebSocket | done |
| U3 | Picker: queue (to pick + waiting for a courier), pick list in walking order, short picks, pack, hand over to the courier at the door | done |
| U4 | Store ops: key numbers, live courier map (Leaflet + OpenStreetMap, polling), open orders, stock with sold-out / low / expiring / marked-down flags, reorders (buyers approve) | done |
| U5 | Docker (nginx serving the app and proxying to the BFF), compose, Playwright end-to-end test (`e2e/`) | done |
| R4 | Restaurant side: Restaurants, menu + checkout, order progress, Kitchen screen; restaurant e2e test | done |
| K6 | Rider screen (`/rider`): offers over WebSocket (`watch-offers`) with a 5 s polling safety net, pay/km/countdown card, accept/decline, delivery steps | done |

## Run

Needs the backend running (docker compose with the `apps` profile) and Node 22+.

```bash
cd frontend
npm install
npm run dev        # http://localhost:3000
npm test           # Vitest + Testing Library (jsdom), no backend needed
npm run build      # type-check + production build into dist/
npm run lint
```

The first time on an existing Keycloak, allow the new address once:
`./infra/keycloak/add-service-clients.sh` (adds `http://localhost:3000/*` to the `bff-gateway` client).

## Run it in Docker

```bash
cd "/Volumes/Project/Coding Project/GitHub/quickdrop"
docker compose -f infra/docker-compose.yml --profile apps up -d --build frontend
```

Open http://localhost:3000 (stop `npm run dev` first: same port). The image is two stages: Node
builds the static files, then **nginx** (unprivileged, port 8080 inside) serves them and forwards
`/api`, `/oauth2`, `/login`, `/logout` and the `/ws` tracking socket to the gateway, with the
`Host` header unchanged, exactly like the Vite dev proxy. So the browser sees one origin, the
session cookie stays HttpOnly and same-site, and the login redirect comes back to :3000.

| nginx does | Why |
|---|---|
| `index.html` for unknown paths, `no-cache` | client-side routes work on reload; a new deploy is picked up at once |
| `/assets/*` cached for a year | Vite puts a content hash in every file name |
| Content-Security-Policy | scripts only from this origin; map tiles only from OpenStreetMap; no framing |
| looks the gateway up per request | starts even when the gateway is not up yet |
| `GET /healthz` | Docker health check |

`BFF_URL` (default `http://bff-gateway:8080`) and `DNS_RESOLVER` (default Docker's `127.0.0.11`)
configure it for other environments.
