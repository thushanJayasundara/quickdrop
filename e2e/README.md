# End-to-end tests

Playwright tests that drive the **running** system the way people use it: real Keycloak login,
the gateway, every service, Kafka and the simulated couriers. Nothing is mocked.

| Test | What it proves |
|---|---|
| an order goes from the shop to a courier | customer orders → picker picks (walking order) and packs → a courier is dispatched and comes to the door → hand-over → the customer's page moved through every stage live, without a reload |
| store ops shows couriers and orders | the dashboard joins four services and draws the couriers on the map |
| pages for staff are closed to a customer | the screen says no, and so does the API (the service checks the role in the token) |

## Run

```bash
cd "/Volumes/Project/Coding Project/GitHub/quickdrop"
docker compose -f infra/docker-compose.yml --profile apps up -d --build   # the whole stack, app on :3000
cd e2e
npm install
npx playwright install chromium   # once
npm test                          # headless; npm run test:headed to watch it
npm run report                    # the HTML report (traces and videos of failures)
```

`E2E_BASE_URL` points the tests elsewhere (default `http://localhost:3000`; `npm run dev` works too).

## Before a run

- The first test needs a **free simulated courier**. Couriers wait at the store door until a bag
  is handed over, so bags left packed by earlier manual tests keep them busy. If the test stops
  with "no free courier", open the Picker screen as `picker@quickdrop.dev` and hand those bags over.
- The test tops up the milk it buys itself (a small delivery through the inventory API as admin),
  so earlier runs cannot sell it out.
- Not part of CI: it needs the full stack. CI runs each service's own unit and integration tests.
