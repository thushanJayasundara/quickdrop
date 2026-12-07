import { describe, expect, it } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user, type Routes } from "../test/render";

const VENUE = "bee00000-0000-4000-8000-000000000001";
const BURGER = "bee10000-0000-4000-8000-000000000101";
const venue = { id: VENUE, name: "Kuja Burger", cuisine: "Burgers", address: "x", lat: 0, lng: 0, open: true, prepMinutes: 12, version: 1 };
const order = (id: string, status: string, extra: object = {}) => ({
  id, status, customerId: "c", venue: { id: VENUE, name: "Kuja Burger", lat: 0, lng: 0 },
  delivery: { address: "Kielotie 7", lat: 0, lng: 0 },
  lines: [{ menuItemId: BURGER, name: "Cheeseburger", unitPriceCents: 1290, quantity: 2, lineTotalCents: 2580 }],
  distanceMeters: 1800, subtotalCents: 2580, deliveryFeeCents: 240, totalCents: 2820,
  createdAt: new Date().toISOString(), updatedAt: "", version: 0, ...extra,
});
const NEW = "11111111-0000-4000-8000-000000000001";
const COOKING = "22222222-0000-4000-8000-000000000002";
const WAITING = "33333333-0000-4000-8000-000000000003";
const HERE = "44444444-0000-4000-8000-000000000004";

const kitchen = (orders: unknown[]): Routes => ({
  "/api/me": [200, user(["VENUE"], "Veera")],
  "/api/venues/mine": [200, [venue]],
  [`/api/venues/${VENUE}`]: [200, { venue, items: [{ id: BURGER, name: "Cheeseburger", description: "", category: "Burgers", priceCents: 1290, available: true, version: 1 }] }],
  [`/api/restaurant-orders/venues/${VENUE}`]: [200, orders],
});

describe("the kitchen", () => {
  it("sorts orders into new, preparing and ready", async () => {
    fakeBackend(kitchen([
      order(NEW, "PLACED"),
      order(COOKING, "ACCEPTED", { readyBy: new Date(Date.now() + 8 * 60_000).toISOString(), courier: { courierId: "k", status: "ASSIGNED", etaSeconds: 240 } }),
      order(WAITING, "READY"),
    ]));
    renderApp("/kitchen");

    const fresh = await screen.findByRole("region", { name: "New" });
    expect(await within(fresh).findByRole("article", { name: "Order 11111111" })).toBeInTheDocument();
    const cooking = screen.getByRole("region", { name: "Preparing" });
    expect(within(cooking).getByText(/Ready in [78] min/)).toBeInTheDocument();
    expect(within(cooking).getByText("Courier on the way (4 min)")).toBeInTheDocument();
    expect(within(screen.getByRole("region", { name: "Ready" })).getByText("Looking for a courier…")).toBeInTheDocument();
  });

  it("accepting calls order-service", async () => {
    let accepted = false;
    fakeBackend({
      ...kitchen([order(NEW, "PLACED")]),
      [`POST /api/restaurant-orders/${NEW}/accept`]: () => { accepted = true; return [200, order(NEW, "ACCEPTED")]; },
    });
    renderApp("/kitchen");

    await userEvent.click(await screen.findByRole("button", { name: "Accept" }));
    await waitFor(() => expect(accepted).toBe(true));
  });

  it("a rejection needs a reason", async () => {
    let reason = "";
    fakeBackend({
      ...kitchen([order(NEW, "PLACED")]),
      [`POST /api/restaurant-orders/${NEW}/reject`]: (init) => { reason = JSON.parse(String(init?.body)).reason; return [200, order(NEW, "CANCELLED")]; },
    });
    renderApp("/kitchen");

    await userEvent.click(await screen.findByRole("button", { name: "Reject" }));
    expect(screen.getByRole("button", { name: "Reject order" })).toBeDisabled();
    await userEvent.type(screen.getByRole("textbox", { name: "Reason" }), "out of buns");
    await userEvent.click(screen.getByRole("button", { name: "Reject order" }));
    await waitFor(() => expect(reason).toBe("out of buns"));
  });

  it("hand over only works once the courier is at the door", async () => {
    fakeBackend(kitchen([
      order(WAITING, "READY", { courier: { courierId: "k", status: "ASSIGNED", etaSeconds: 120 } }),
      order(HERE, "READY", { courier: { courierId: "k2", status: "AT_PICKUP" } }),
    ]));
    renderApp("/kitchen");

    const waiting = await screen.findByRole("article", { name: "Order 33333333" });
    expect(within(waiting).getByRole("button", { name: "Hand over" })).toBeDisabled();
    const here = screen.getByRole("article", { name: "Order 44444444" });
    expect(within(here).getByText("Courier at the door")).toBeInTheDocument();
    expect(within(here).getByRole("button", { name: "Hand over" })).toBeEnabled();
  });

  it("a user with no restaurant is told to get invited", async () => {
    fakeBackend({ "/api/me": [200, user(["VENUE"])], "/api/venues/mine": [200, []] });
    renderApp("/kitchen");
    expect(await screen.findByText("No restaurant yet")).toBeInTheDocument();
  });
});
