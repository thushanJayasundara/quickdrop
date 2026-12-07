import { describe, expect, it } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user, type Routes } from "../test/render";

const ME = user(["PICKER"]).subject;
const ID = "1c591715-1fd7-439b-85f6-9baf81b9e7df";
const BASE = `/api/fulfillment/orders/${ID}`;
const COURIER = "c0ffee00-0000-4000-8000-000000000001";

type Line = { productId: string; location: string; ordered: number; picked: number; short: boolean; name: string; unitPriceCents: number };

/** A tiny fulfillment-service: same rules as the Go domain, enough to drive the screen. */
function fakeFulfillment(start: { status: string; pickerId?: string }) {
  const state = {
    status: start.status,
    pickerId: start.pickerId,
    courierId: undefined as string | undefined,
    lines: [
      // the walk visits bread (A-01-1) before milk (B-04-2): the server decides, not the array order
      { productId: "milk", location: "B-04-2", ordered: 2, picked: 0, short: false, name: "Milk 1 l", unitPriceCents: 249 },
      { productId: "bread", location: "A-01-1", ordered: 1, picked: 0, short: false, name: "Rye bread 500 g", unitPriceCents: 299 },
    ] as Line[],
    calls: [] as string[],
  };
  const view = () => [200, {
    id: ID, storeId: "s", customerId: "c", status: state.status, pickerId: state.pickerId, courierId: state.courierId,
    version: 1, createdAt: new Date().toISOString(), updatedAt: "", lines: state.lines.map((l) => ({ ...l })),
    subtotalCents: 797, chargedCents: state.lines.reduce((n, l) => n + l.picked * l.unitPriceCents, 0),
  }] as [number, unknown];
  const body = (init?: RequestInit) => JSON.parse(String(init?.body ?? "{}"));
  const line = (id: string) => state.lines.find((l) => l.productId === id)!;
  const conflict = [409, { title: "Conflict", status: 409, detail: "not allowed now" }] as [number, unknown];

  const routes: Routes = {
    "/api/me": [200, user(["PICKER"])],
    [BASE]: view,
    [`${BASE}/pick-list`]: () => [200, [...state.lines]
      .filter((l) => !l.short && l.picked < l.ordered)
      .sort((a, b) => a.location.localeCompare(b.location)) // walking order
      .map((l) => ({ productId: l.productId, location: l.location, quantity: l.ordered - l.picked }))],
    [`POST ${BASE}/start-picking`]: () => { state.calls.push("start"); state.status = "PICKING"; state.pickerId = ME; return view(); },
    [`POST ${BASE}/picks`]: (init) => {
      const { productId, quantity } = body(init);
      state.calls.push(`pick ${productId} ${quantity}`);
      const l = line(productId);
      if (l.picked + quantity > l.ordered) return conflict;
      l.picked += quantity;
      return view();
    },
    [`POST ${BASE}/shorts`]: (init) => { const { productId } = body(init); state.calls.push(`short ${productId}`); line(productId).short = true; return view(); },
    [`POST ${BASE}/finish-picking`]: () => { state.calls.push("finish"); state.status = "PICKED"; return view(); },
    [`POST ${BASE}/pack`]: () => { state.calls.push("pack"); state.status = "PACKED"; return view(); },
    [`POST ${BASE}/hand-over`]: (init) => {
      state.calls.push(`hand-over ${body(init).courierId}`); state.status = "HANDED_OVER"; state.courierId = body(init).courierId; return view();
    },
    [`/api/couriers/orders/${ID}/assignment`]: [200, { id: "a", orderId: ID, status: "AT_PICKUP", courierId: COURIER }],
    [`POST ${BASE}/cancel`]: (init) => { state.calls.push(`cancel: ${body(init).reason}`); state.status = "CANCELLED"; return view(); },
  };
  return { state, routes };
}

describe("picking one order", () => {
  it("walks the shelves in the server's order, handles a short pick, packs and hands over", async () => {
    const { state, routes } = fakeFulfillment({ status: "PLACED" });
    fakeBackend(routes);
    renderApp(`/picker/orders/${ID}`);

    await userEvent.click(await screen.findByRole("button", { name: "Start picking" }));

    // bread is first: A-01-1 comes before B-04-2 on the walk
    expect(await screen.findByText("A-01-1")).toHaveClass("location");
    await userEvent.click(screen.getByRole("button", { name: "Picked 1" }));

    // milk: take one, then the shelf is empty
    expect(await screen.findByText(/take 2/)).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Picked 1" }));
    expect(await screen.findByText(/take 1/)).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Not on the shelf" }));

    await userEvent.click(await screen.findByRole("button", { name: "Finish picking" }));
    await userEvent.click(await screen.findByRole("button", { name: "Bag is packed" }));

    expect(await screen.findByText("The courier is at the door.")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Hand over the bag" }));

    expect(await screen.findByText("The bag is with the courier.")).toBeInTheDocument();
    expect(state.calls).toEqual(["start", "pick bread 1", "pick milk 1", "short milk", "finish", "pack", `hand-over ${COURIER}`]);
  });

  it("the pick buttons stay disabled until the list shows the next item (no double pick)", async () => {
    const { state, routes } = fakeFulfillment({ status: "PICKING", pickerId: ME });
    const list = routes[`${BASE}/pick-list`] as () => [number, unknown];
    let hold: Promise<void> | null = null;
    let release = () => {};
    routes[`${BASE}/pick-list`] = async () => { if (hold) await hold; return list(); };
    fakeBackend(routes);
    renderApp(`/picker/orders/${ID}`);

    const bread = await screen.findByRole("button", { name: "Picked 1" });
    hold = new Promise((r) => { release = r; }); // the next list is slow to arrive
    await userEvent.click(bread);

    // the pick is saved, the new list is still on its way: the old button must not work
    await waitFor(() => expect(state.calls).toEqual(["pick bread 1"]));
    expect(screen.getByRole("button", { name: "Picked 1" })).toBeDisabled();

    release();
    expect(await screen.findByText(/take 2/)).toBeInTheDocument(); // milk is next
    expect(screen.getByRole("button", { name: "Picked 2" })).toBeEnabled();
  });

  it("shows only a message on an order another picker has", async () => {
    const { routes } = fakeFulfillment({ status: "PICKING", pickerId: "someone-else" });
    fakeBackend(routes);
    renderApp(`/picker/orders/${ID}`);

    expect(await screen.findByText("Another picker is working on this order.")).toBeInTheDocument();
    expect(screen.queryAllByRole("button").map((b) => b.textContent)).toEqual(["Log out"]); // no picking actions
  });

  it("a refused action is explained and the order is reloaded", async () => {
    const { routes } = fakeFulfillment({ status: "PICKING", pickerId: ME });
    routes[`POST ${BASE}/picks`] = [409, { title: "Conflict", status: 409, detail: "order was changed by another request" }];
    fakeBackend(routes);
    renderApp(`/picker/orders/${ID}`);

    await userEvent.click(await screen.findByRole("button", { name: "Picked 1" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("Someone else changed this order first");
  });

  it("when the stock is gone at packing, the picker can cancel instead of being stuck", async () => {
    const { state, routes } = fakeFulfillment({ status: "PICKED", pickerId: ME });
    routes[`POST ${BASE}/pack`] = () => {
      state.calls.push("pack");
      return [409, { title: "Conflict", status: 409, detail: "the stock for this order is gone" }];
    };
    fakeBackend(routes);
    renderApp(`/picker/orders/${ID}`);

    await userEvent.click(await screen.findByRole("button", { name: "Bag is packed" }));
    expect(await screen.findByRole("heading", { name: "The stock for this order is gone" })).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Cancel order" }));

    expect(await screen.findByRole("heading", { name: "Cancelled" })).toBeInTheDocument();
    expect(state.calls).toEqual(["pack", "cancel: out of stock at packing: the hold ran out"]);
  });

  it("does not offer the hand-over before the courier is at the door", async () => {
    const { routes } = fakeFulfillment({ status: "PACKED" });
    routes[`/api/couriers/orders/${ID}/assignment`] = [200, {
      id: "a", orderId: ID, status: "ASSIGNED", courierId: COURIER, etaSeconds: 240, assignedAt: new Date().toISOString(),
    }];
    fakeBackend(routes);
    renderApp(`/picker/orders/${ID}`);

    expect(await screen.findByText(/A courier is on the way, about 4 min/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Hand over the bag" })).toBeNull();
  });
});
