import { expect, type Browser, type Page } from "@playwright/test";

/** Demo users from infra/keycloak/quickdrop-realm.json. */
export const USERS = {
  customer: "customer@quickdrop.dev",
  picker: "picker@quickdrop.dev",
  admin: "admin@quickdrop.dev",
} as const;
const PASSWORD = process.env.E2E_PASSWORD ?? "password";

/** The demo dark store and a product it sells (the same ids in every service's seed data). */
export const STORE = "11111111-1111-1111-1111-111111111111";
export const MILK = { id: "22222222-2222-2222-2222-222222222222", name: "Milk 1 l" };

/**
 * Logs in through the real flow: app → gateway → Keycloak login page → back to the app with an
 * HttpOnly session cookie. Each user gets their own browser context (own cookies), like two
 * people on two phones.
 */
export async function loggedIn(browser: Browser, email: string): Promise<Page> {
  const context = await browser.newContext();
  const page = await context.newPage();
  await page.goto("/");
  await page.getByRole("button", { name: "Log in", exact: true }).click();

  // Keycloak's login form (its own page on localhost:8081)
  await page.locator("#username").fill(email);
  await page.locator("#password").fill(PASSWORD);
  await page.locator("#kc-login").click();

  await expect(page.getByRole("button", { name: "Log out" })).toBeVisible();
  return page;
}

/**
 * Calls the API as the page's user, with the session cookie and the CSRF header the gateway
 * asks for on every change (the XSRF-TOKEN cookie's value, which only our own pages can read).
 */
export async function apiPost(page: Page, path: string, body: unknown): Promise<void> {
  const cookies = await page.context().cookies();
  const xsrf = cookies.find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
  const res = await page.request.post(path, { data: body, headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf) } });
  expect(res.status(), `${path}: ${await res.text()}`).toBeLessThan(300);
}

/** A date like 2026-12-17, n days from today. */
export function daysFromNow(n: number): string {
  return new Date(Date.now() + n * 86_400_000).toISOString().slice(0, 10);
}

/** The stage the live tracking timeline marks as current. */
export const currentStage = (page: Page) =>
  page.getByRole("list", { name: "Order progress" }).locator('[aria-current="step"]');
