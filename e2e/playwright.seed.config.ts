import { defineConfig, devices } from "@playwright/test";

/** `npm run seed`: fills the shelves of the running stack (see seed/stock.seed.ts). */
export default defineConfig({
  testDir: "./seed",
  testMatch: "*.seed.ts",
  workers: 1,
  retries: 0,
  reporter: [["list"]],
  use: { baseURL: process.env.E2E_BASE_URL ?? "http://localhost:3000" },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
