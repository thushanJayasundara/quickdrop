import { expect, test } from "@playwright/test";
import { CHEESEBURGER, currentStage, expectAFreeCourier, KUJA, loggedIn, USERS } from "./helpers";

/**
 * The restaurant flow across the whole system:
 *
 *   customer orders ─▶ kitchen accepts ─▶ courier-service dispatches a courier to the restaurant
 *        ▲                  │ food ready          │ courier arrives (courier.dispatch → order-service)
 *        └── order page ◀───┴── kitchen hands the food over ─▶ on the way
 *
 * Services on the way: gateway, Keycloak, venue-service (menu and prices over gRPC),
 * order-service (outbox → restaurant.orders), Kafka, courier-service and its simulated couriers.
 */
test("a restaurant order goes from the menu to a courier", async ({ browser }) => {
  await expectAFreeCourier(await loggedIn(browser, USERS.admin));

  // The kitchen opens Kuja Burger and makes sure the cheeseburger is on (earlier runs or a demo may have changed both).
  const kitchen = await loggedIn(browser, USERS.venue);
  await kitchen.getByRole("link", { name: "Kitchen", exact: true }).click();
  // venue@ works at several restaurants (demo data): wait for the page, then choose Kuja Burger.
  await expect(kitchen.locator(".venue-bar")).toBeVisible();
  const pickVenue = kitchen.getByRole("combobox", { name: /^Restaurant/ });
  if (await pickVenue.count() > 0) await pickVenue.selectOption({ label: KUJA.name });
  await expect(kitchen.locator(".venue-bar")).toContainText(KUJA.name);
  const open = kitchen.getByRole("button", { name: "Open for orders" });
  if (await open.isVisible()) await open.click();
  await expect(kitchen.getByRole("button", { name: "Close for orders" })).toBeVisible();
  const backOn = kitchen.getByRole("button", { name: `Back on: ${CHEESEBURGER.name}` });
  if (await backOn.isVisible()) await backOn.click();
  await expect(kitchen.getByRole("button", { name: `Sold out: ${CHEESEBURGER.name}` })).toBeVisible();

  // The customer orders two cheeseburgers; the total comes from the server, delivery fee included.
  const customer = await loggedIn(browser, USERS.customer);
  await customer.getByRole("link", { name: "Restaurants", exact: true }).click();
  // the restaurant tile (not a link to an earlier order there)
  await customer.locator(`a[href="/restaurants/${KUJA.id}"]`).click();
  const add = customer.getByRole("button", { name: `Add ${CHEESEBURGER.name}` });
  await add.click();
  await add.click();
  await expect(customer.getByLabel(`${CHEESEBURGER.name} in cart`)).toHaveText("2");
  await expect(customer.getByText(/^Delivery \(\d+\.\d km\)$/)).toBeVisible();
  await customer.getByRole("button", { name: "Order", exact: true }).click();

  await expect(customer).toHaveURL(/\/restaurants\/orders\/[0-9a-f-]{36}$/);
  const orderId = customer.url().split("/").pop()!;
  await expect(currentStage(customer)).toHaveText("Placed");

  // The kitchen sees it as new, accepts it (this dispatches a courier) and cooks.
  const ticket = kitchen.getByRole("article", { name: `Order ${orderId.slice(0, 8)}` });
  await expect(kitchen.getByRole("region", { name: "New" }).getByRole("article", { name: `Order ${orderId.slice(0, 8)}` })).toBeVisible();
  await ticket.getByRole("button", { name: "Accept" }).click();
  await expect(currentStage(customer)).toHaveText("Preparing");

  await ticket.getByRole("button", { name: "Food is ready" }).click();
  await expect(kitchen.getByRole("region", { name: "Ready" }).getByRole("article", { name: `Order ${orderId.slice(0, 8)}` })).toBeVisible();
  await expect(currentStage(customer)).toHaveText("Ready");

  // A simulated courier rides to the restaurant; until it is there, the food cannot be handed over.
  await expect(ticket.getByText("Courier at the door")).toBeVisible({ timeout: 150_000 });
  await ticket.getByRole("button", { name: "Hand over" }).click();
  await expect(ticket).toHaveCount(0); // gone from the kitchen

  await expect(currentStage(customer)).toHaveText(/On the way|Delivered/, { timeout: 30_000 });
});

test("the kitchen is closed to a customer, the restaurants to a kitchen user", async ({ browser }) => {
  const customer = await loggedIn(browser, USERS.customer);
  await customer.goto("/kitchen");
  await expect(customer.getByText("Not for your role")).toBeVisible();

  const kitchen = await loggedIn(browser, USERS.venue);
  await kitchen.goto("/restaurants");
  await expect(kitchen.getByText("Not for your role")).toBeVisible();
});
