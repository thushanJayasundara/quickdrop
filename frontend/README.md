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

## Build plan

| Step | What | Status |
|---|---|---|
| U1 | Vite + React + TS app shell, BFF login/logout, CSRF-aware API client, role-based navigation, tests, CI | done |
| U2 | Shop: catalog with prices, cart, checkout, live tracking over WebSocket | done |
| U3 | Picker: queue (to pick + waiting for a courier), pick list in walking order, short picks, pack, hand over to the courier at the door | done |
| U4 | Store ops: key numbers, live courier map (Leaflet + OpenStreetMap, polling), open orders, stock with sold-out / low / expiring / marked-down flags, reorders (buyers approve) | done |
| U5 | Docker (nginx serving the app and proxying to the BFF), compose, Playwright end-to-end test | next |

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
