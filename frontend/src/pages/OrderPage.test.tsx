import { beforeEach, describe, expect, it } from "vitest";
import { act, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user } from "../test/render";
import { FakeWebSocket } from "../test/fakeWebSocket";

const ORDER = "fcb56641-f048-4894-99d0-c940a2ef37d8";
const order = (status: string) => ({
  id: ORDER, storeId: "s", customerId: "c", status, version: 1, createdAt: "", updatedAt: "",
  lines: [
    { productId: "milk", location: "A-02-1", ordered: 2, picked: 1, short: true, name: "Milk 1 l", unitPriceCents: 124 },
    { productId: "bread", location: "B-05-2", ordered: 1, picked: 1, short: false, name: "Rye bread 500 g", unitPriceCents: 299 },
  ],
  subtotalCents: 547, chargedCents: 423,
});

describe("the order page", () => {
  beforeEach(() => FakeWebSocket.install());

  it("shows the lines and follows the order live", async () => {
    fakeBackend({ "/api/me": [200, user(["CUSTOMER"])], [`/api/fulfillment/orders/${ORDER}`]: [200, order("PACKED")] });
    renderApp(`/shop/orders/${ORDER}`);

    expect(await screen.findByText(/only 1 in stock/)).toBeInTheDocument();
    expect(screen.getByText(/Charged/)).toBeInTheDocument();

    const ws = FakeWebSocket.last();
    act(() => ws.open());
    act(() => ws.receive({ type: "snapshot", order: {
      orderId: ORDER, stage: "COURIER_ASSIGNED", message: "A courier is on the way to the store",
      orderStatus: "PACKED", deliveryStatus: "ASSIGNED", courierEta: new Date(Date.now() + 5 * 60_000).toISOString(),
      updatedAt: "2026-12-07T10:00:00Z",
    } }));

    expect(await screen.findByText(/A courier is on the way to the store/)).toHaveTextContent(/in about 5 min/);
    expect(screen.getByText("Courier coming")).toHaveAttribute("aria-current", "step");
  });

  it("an order still waiting for a picker can be cancelled", async () => {
    let cancelled = false;
    fakeBackend({
      "/api/me": [200, user(["CUSTOMER"])],
      [`/api/fulfillment/orders/${ORDER}`]: () => [200, order(cancelled ? "CANCELLED" : "PLACED")],
      [`POST /api/fulfillment/orders/${ORDER}/cancel`]: () => { cancelled = true; return [200, order("CANCELLED")]; },
    });
    renderApp(`/shop/orders/${ORDER}`);

    await userEvent.click(await screen.findByRole("button", { name: "Cancel order" }));

    expect(cancelled).toBe(true);
    expect(screen.queryByRole("button", { name: "Cancel order" })).not.toBeInTheDocument();
  });

  it("someone else's order is not found", async () => {
    fakeBackend({ "/api/me": [200, user(["CUSTOMER"])], [`/api/fulfillment/orders/${ORDER}`]: [404, { title: "Not found", status: 404 }] });
    renderApp(`/shop/orders/${ORDER}`);
    expect(await screen.findByText("Order not found")).toBeInTheDocument();
  });
});
