import { defineConfig, devices } from "@playwright/test";

/**
 * End-to-end tests against the RUNNING stack: docker compose with the apps profile, the app on
 * http://localhost:3000 (the frontend container or `npm run dev`). Nothing is mocked: real
 * Keycloak login, the gateway, every service, Kafka, and the simulated couriers.
 */
export default defineConfig({
  testDir: "./tests",
  // One flow walks through many services and waits for a simulated courier: give it time.
  timeout: 4 * 60_000,
  expect: { timeout: 15_000 },
  fullyParallel: false,
  workers: 1, // the tests share one store and its couriers
  retries: 0,
  reporter: [["list"], ["html", { open: "never" }]],
  use: {
    baseURL: process.env.E2E_BASE_URL ?? "http://localhost:3000",
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
    video: "retain-on-failure",
  },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
