import { describe, expect, it } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user, type Routes } from "../test/render";

const VENUE = "bee00000-0000-4000-8000-000000000001";
const BURGER = "bee10000-0000-4000-8000-000000000101";
const FRIES = "bee10000-0000-4000-8000-000000000103";
const ORDER = "aaaaaaaa-0000-4000-8000-000000000001";

const venue = (open: boolean) => ({
  id: VENUE, name: "Kuja Burger", cuisine: "Burgers", address: "Tikkurilantie 1", lat: 60.2925, lng: 25.0401, open, prepMinutes: 12, version: 1,
});
const menu = (open = true): Routes => ({
  "/api/me": [200, user(["CUSTOMER"])],
  [`/api/venues/${VENUE}`]: [200, {
    venue: venue(open),
    items: [
      { id: BURGER, name: "Cheeseburger", description: "beef, cheddar", category: "Burgers", priceCents: 1290, available: true, version: 1 },
      { id: FRIES, name: "Fries", description: "", category: "Sides", priceCents: 450, available: false, version: 2 },
    ],
  }],
});
const quote = { venueId: VENUE, venueName: "Kuja Burger", lines: [], distanceMeters: 1800, subtotalCents: 2580, deliveryFeeCents: 240, totalCents: 2820 };
const placed = {
  id: ORDER, status: "PLACED", customerId: "c", venue: { id: VENUE, name: "Kuja Burger", lat: 0, lng: 0 },
  delivery: { address: "Kielotie 7", lat: 60.2895, lng: 25.036 },
  lines: [{ menuItemId: BURGER, name: "Cheeseburger", unitPriceCents: 1290, quantity: 2, lineTotalCents: 2580 }],
  distanceMeters: 1800, subtotalCents: 2580, deliveryFeeCents: 240, totalCents: 2820, createdAt: new Date().toISOString(), updatedAt: "", version: 0,
};
const norm = (s: string | null | undefined) => (s ?? "").replace(/\s/g, " ");

describe("ordering from a restaurant", () => {
  it("shows the menu by category, with sold-out dishes you cannot add", async () => {
    fakeBackend(menu());
    renderApp(`/restaurants/${VENUE}`);

    expect(await screen.findByRole("heading", { name: "Kuja Burger" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Burgers" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Sides" })).toBeInTheDocument();
    expect(screen.getByText("sold out")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Add Fries" })).not.toBeInTheDocument();
  });

  it("a closed restaurant shows its menu but takes no orders", async () => {
    fakeBackend(menu(false));
    renderApp(`/restaurants/${VENUE}`);

    expect(await screen.findByText(/Closed right now/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add Cheeseburger" })).toBeDisabled();
  });

  it("shows the server's total with the delivery fee, and orders with a client-chosen id", async () => {
    let body: { orderId: string; items: unknown[]; delivery: { address: string } } | undefined;
    fakeBackend({
      ...menu(),
      "POST /api/restaurant-orders/quote": [200, quote],
      "POST /api/restaurant-orders": (init) => { body = JSON.parse(String(init?.body)); return [201, placed]; },
      [`/api/restaurant-orders/${ORDER}`]: [200, placed],
    });
    renderApp(`/restaurants/${VENUE}`);

    const add = await screen.findByRole("button", { name: "Add Cheeseburger" });
    await userEvent.click(add);
    await userEvent.click(add);

    await waitFor(() => expect(norm(screen.getByRole("complementary", { name: "Cart" }).textContent)).toContain("Total28,20 €"));
    expect(norm(screen.getByText(/Delivery \(1.8 km\)/).parentElement?.textContent)).toContain("2,40 €");

    await userEvent.click(screen.getByRole("button", { name: "Order" }));

    expect(await screen.findByText("Waiting for Kuja Burger to accept your order.")).toBeInTheDocument();
    expect(body?.orderId).toMatch(/^[0-9a-f-]{36}$/);
    expect(body?.items).toEqual([{ menuItemId: BURGER, quantity: 2 }]);
    expect(body?.delivery.address).toBe("Kielotie 7, Vantaa");
  });

  it("explains a refusal from the server and lets you try again", async () => {
    fakeBackend({
      ...menu(),
      "POST /api/restaurant-orders/quote": [200, quote],
      "POST /api/restaurant-orders": [422, { title: "Sold out", status: 422, detail: "Cheeseburger is sold out" }],
    });
    renderApp(`/restaurants/${VENUE}`);

    await userEvent.click(await screen.findByRole("button", { name: "Add Cheeseburger" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "Order" })).toBeEnabled());
    await userEvent.click(screen.getByRole("button", { name: "Order" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("Cheeseburger is sold out");
    expect(screen.getByRole("button", { name: "Order" })).toBeEnabled();
  });
});
