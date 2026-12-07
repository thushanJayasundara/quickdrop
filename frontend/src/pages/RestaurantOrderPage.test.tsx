import { describe, expect, it } from "vitest";
import { screen } from "@testing-library/react";
import { fakeBackend, renderApp, user } from "../test/render";

const ID = "aaaaaaaa-0000-4000-8000-000000000001";
const order = (status: string, extra: object = {}) => ({
  id: ID, status, customerId: "c", venue: { id: "v", name: "Kuja Burger", lat: 0, lng: 0 },
  delivery: { address: "Kielotie 7", lat: 0, lng: 0 },
  lines: [{ menuItemId: "m", name: "Cheeseburger", unitPriceCents: 1290, quantity: 1, lineTotalCents: 1290 }],
  distanceMeters: 1800, subtotalCents: 1290, deliveryFeeCents: 240, totalCents: 1530,
  createdAt: "", updatedAt: "", version: 0, ...extra,
});

describe("a restaurant order", () => {
  it("shows the current step and can be cancelled while still waiting", async () => {
    fakeBackend({ "/api/me": [200, user(["CUSTOMER"])], [`/api/restaurant-orders/${ID}`]: [200, order("PLACED")] });
    renderApp(`/restaurants/orders/${ID}`);

    expect(await screen.findByText("Placed")).toHaveAttribute("aria-current", "step");
    expect(screen.getByRole("button", { name: "Cancel order" })).toBeInTheDocument();
  });

  it("once on the way there is no cancel button", async () => {
    fakeBackend({ "/api/me": [200, user(["CUSTOMER"])], [`/api/restaurant-orders/${ID}`]: [200, order("PICKED_UP")] });
    renderApp(`/restaurants/orders/${ID}`);

    expect(await screen.findByText("On the way")).toHaveAttribute("aria-current", "step");
    expect(screen.queryByRole("button", { name: "Cancel order" })).not.toBeInTheDocument();
  });

  it("someone else's order is simply not found", async () => {
    fakeBackend({ "/api/me": [200, user(["CUSTOMER"])], [`/api/restaurant-orders/${ID}`]: [404, { title: "Not Found", status: 404 }] });
    renderApp(`/restaurants/orders/${ID}`);
    expect(await screen.findByText("Order not found")).toBeInTheDocument();
  });
});
