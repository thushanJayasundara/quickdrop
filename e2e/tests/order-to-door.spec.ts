import { expect, test } from "@playwright/test";
import { apiPost, currentStage, daysFromNow, loggedIn, MILK, STORE, USERS } from "./helpers";

/**
 * The grocery flow across the whole system, as the people involved see it:
 *
 *   customer orders ─▶ picker picks and packs ─▶ a courier is dispatched and comes to the door
 *        ▲                                                 │
 *        └──────── live tracking (WebSocket) ◀─────────────┘  picker hands the bag over
 *
 * Services on the way: gateway, Keycloak, catalog (prices), fulfillment, inventory (reserve and
 * commit), Kafka, courier-service (dispatch and its simulated couriers), notification-service.
 */
test("an order goes from the shop to a courier, and the customer watches it live", async ({ browser }) => {
  // Arrange: the store gets a fresh delivery of milk, so earlier runs cannot have sold it out,
  // and at least one simulated courier must be free to come to the door.
  const admin = await loggedIn(browser, USERS.admin);
  // Dispatch only uses free couriers with a fresh position (under 2 minutes old) near the store.
  const map = (await (await admin.request.get(`/api/couriers/map?lat=60.2925&lng=25.044&radius=5000`)).json()) as
    { status: string; seenAt: string }[];
  const ready = map.filter((c) => c.status === "AVAILABLE" && Date.now() - Date.parse(c.seenAt) < 60_000);
  expect(ready.length, "no free courier with a live position near the store: "
    + "hand over the bags waiting at the door (Picker screen) first").toBeGreaterThan(0);
  await apiPost(admin, `/api/inventory/stores/${STORE}/deliveries`,
    { productId: MILK.id, quantity: 4, expiresOn: daysFromNow(10) });

  // The customer buys two milks.
  const customer = await loggedIn(browser, USERS.customer);
  await customer.getByRole("link", { name: "Shop", exact: true }).click();
  await customer.getByRole("button", { name: `Add ${MILK.name}` }).click();
  await customer.getByRole("button", { name: `Add ${MILK.name}` }).click();
  await expect(customer.getByLabel(`${MILK.name} in cart`)).toHaveText("2");
  await customer.getByRole("button", { name: "Place order" }).click();

  await expect(customer).toHaveURL(/\/shop\/orders\/[0-9a-f-]{36}$/);
  const orderId = customer.url().split("/").pop()!;
  await expect(currentStage(customer)).toHaveText("Placed");

  // The picker takes this order, walks the shelves and packs the bag.
  const picker = await loggedIn(browser, USERS.picker);
  await picker.goto(`/picker/orders/${orderId}`);
  await picker.getByRole("button", { name: "Start picking" }).click();
  const finish = picker.getByRole("button", { name: "Finish picking" });
  const progress = picker.getByText(/^\d+ of \d+ items done$/);
  for (let stop = 0; stop < 20; stop++) {
    const next = picker.getByRole("button", { name: /^Picked \d+$/ }).first(); // all of the next item
    await expect(next.or(finish)).toBeEnabled(); // the pick list has settled
    if (await finish.isVisible()) break;
    const before = await progress.textContent();
    await next.click();
    await expect(progress).not.toHaveText(before ?? ""); // the pick was saved
  }
  await finish.click();
  await picker.getByRole("button", { name: "Bag is packed" }).click();

  // The customer saw every step without reloading.
  await expect(currentStage(customer)).toHaveText(/Packed|Courier coming|Courier at store/);

  // A simulated courier is dispatched, rides to the store and waits at the door.
  await expect(picker.getByText("The courier is at the door.")).toBeVisible({ timeout: 150_000 });
  await picker.getByRole("button", { name: "Hand over the bag" }).click();
  await expect(picker.getByText("The bag is with the courier.")).toBeVisible();

  await expect(currentStage(customer)).toHaveText(/On the way|Delivered/, { timeout: 30_000 });
});

test("store ops shows the couriers on the map and the open orders", async ({ browser }) => {
  const admin = await loggedIn(browser, USERS.admin);
  await admin.getByRole("link", { name: "Store ops", exact: true }).click();

  await expect(admin.getByRole("heading", { name: /Store ops/ })).toBeVisible();
  await expect(admin.locator(".leaflet-container")).toBeVisible();
  // the store marker plus at least one simulated courier
  await expect.poll(() => admin.locator("path.leaflet-interactive").count(), { timeout: 20_000 }).toBeGreaterThan(1);
  await expect(admin.getByRole("region", { name: "Stock" }).getByRole("row").nth(1)).toBeVisible();
});

test("pages for staff are closed to a customer", async ({ browser }) => {
  const customer = await loggedIn(browser, USERS.customer);
  await customer.goto("/ops");
  await expect(customer.getByRole("heading", { name: "Not for your role" })).toBeVisible();
  // and the API agrees: the gateway forwards the token, the service checks the role
  const res = await customer.request.get(`/api/couriers/map?lat=60.29&lng=25.04`);
  expect(res.status()).toBe(403);
});
