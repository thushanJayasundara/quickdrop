import { describe, expect, it, vi } from "vitest";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user, type Routes } from "../test/render";
import { VANTAA_1 } from "../shop/store";
import type { MapCourier } from "../api/couriers";

// jsdom cannot draw Leaflet: the test checks what reaches the map, not the pixels.
vi.mock("../ops/CourierMap", () => ({
  CourierMap: ({ couriers }: { couriers: MapCourier[] }) => (
    <ul aria-label="map">{couriers.map((c) => <li key={c.courierId}>{c.name}: {c.status}</li>)}</ul>
  ),
}));

const S = VANTAA_1.id;
const ago = (min: number) => new Date(Date.now() - min * 60_000).toISOString();
const order = (id: string, status: string, min: number) => ({
  id, storeId: S, customerId: "c", status, version: 1, createdAt: ago(min), updatedAt: ago(min),
  lines: [{ productId: "milk", location: "A", ordered: 2, picked: 0, short: false, name: "Milk 1 l", unitPriceCents: 249 }],
  subtotalCents: 498, chargedCents: 0,
});
const price = (productId: string, cents: number, source = "BASE") =>
  ({ storeId: S, productId, name: productId, priceCents: cents, basePriceCents: cents, source, label: "" });

function backend(roles: string[]): Routes {
  return {
    "/api/me": [200, user(roles)],
    [`/api/fulfillment/stores/${S}/queue`]: [200, [order("aaaaaaaa-1", "PLACED", 12)]],
    [`/api/fulfillment/stores/${S}/queue?status=PICKED,PACKED`]: [200, [order("bbbbbbbb-1", "PACKED", 4)]],
    "/api/couriers/stats": [200, { available: 3, busy: 2, offline: 1, waitingOrders: 0, oldestWaitSeconds: 0 }],
    [`/api/couriers/map?lat=${VANTAA_1.lat}&lng=${VANTAA_1.lng}&radius=5000`]: [200, [
      { courierId: "c1", name: "Bot 1", vehicle: "BIKE", status: "BUSY", lat: 60.29, lng: 25.05, distanceMeters: 400, seenAt: ago(0) },
      { courierId: "c2", name: "Bot 2", vehicle: "BIKE", status: "AVAILABLE", lat: 60.3, lng: 25.04, distanceMeters: 900, seenAt: ago(0) },
    ]],
    "/api/catalog/products": [200, [
      { id: "milk", sku: "M", name: "Milk 1 l", category: "dairy" },
      { id: "bread", sku: "B", name: "Rye bread", category: "bakery" },
      { id: "eggs", sku: "E", name: "Eggs", category: "dairy" },
    ]],
    [`/api/inventory/stores/${S}/stock?productId=milk&productId=bread&productId=eggs`]: [200, [
      { productId: "milk", onHand: 6, reserved: 2, available: 4 },
      { productId: "bread", onHand: 30, reserved: 0, available: 30 },
      { productId: "eggs", onHand: 1, reserved: 1, available: 0 },
    ]],
    [`/api/inventory/stores/${S}/lots?expiringWithinDays=3`]: [200, [
      { lotId: "l1", productId: "milk", quantity: 3, expiresOn: "2026-12-07", daysLeft: 0 },
    ]],
    [`/api/catalog/stores/${S}/products/milk/price`]: [200, price("milk", 124, "MARKDOWN")],
    [`/api/catalog/stores/${S}/products/bread/price`]: [200, price("bread", 299)],
    [`/api/catalog/stores/${S}/products/eggs/price`]: [200, price("eggs", 349)],
    [`/api/replenishment/stores/${S}/purchase-orders`]: [200, [
      { id: "po1", storeId: S, productId: "eggs", quantity: 24, status: "SUGGESTED", reason: "below reorder point", version: 1, createdAt: "", updatedAt: "" },
      { id: "po2", storeId: S, productId: "milk", quantity: 12, status: "RECEIVED", reason: "old", version: 3, createdAt: "", updatedAt: "" },
    ]],
  };
}

describe("the store ops dashboard", () => {
  it("joins orders, couriers, stock and reorders from their services", async () => {
    fakeBackend(backend(["PICKER"]));
    renderApp("/ops");

    const kpis = await screen.findByRole("region", { name: "Key numbers" });
    expect(await within(kpis).findByText("oldest 12 min")).toBeInTheDocument(); // late: over 10 min
    expect(within(kpis).getByText("3 free")).toBeInTheDocument();
    expect(await within(kpis).findByText("3 items")).toBeInTheDocument(); // milk lot expiring today

    expect(await screen.findByText("Bot 1: BUSY")).toBeInTheDocument();
    expect(screen.getByText("Bot 2: AVAILABLE")).toBeInTheDocument();

    // stock: what needs attention comes first
    const stock = screen.getByRole("region", { name: "Stock" });
    await within(stock).findByText("sold out");
    const names = within(stock).getAllByRole("row").slice(1).map((r) => (r as HTMLTableRowElement).cells[0].textContent);
    expect(names).toEqual(["Eggs", "Milk 1 l", "Rye bread"]);
    expect(within(stock).getByText("expires today")).toBeInTheDocument();
    expect(await within(stock).findByText("marked down")).toBeInTheDocument();

    // reorders: only open ones; a picker sees them but cannot approve
    const reorders = screen.getByRole("region", { name: "Reorders" });
    expect(await within(reorders).findByText("below reorder point")).toBeInTheDocument();
    expect(within(reorders).queryByText("old")).toBeNull();
    expect(within(reorders).queryByRole("button", { name: "Approve" })).toBeNull();
  });

  it("a buyer (ADMIN) can approve a suggested reorder", async () => {
    const routes = backend(["ADMIN"]);
    let approved = "";
    routes["POST /api/replenishment/purchase-orders/po1/approve"] = () => { approved = "po1"; return [200, {}]; };
    fakeBackend(routes);
    renderApp("/ops");

    await userEvent.click(await screen.findByRole("button", { name: "Approve" }));
    expect(approved).toBe("po1");
  });

  it("a service that fails only greys out its own section", async () => {
    const routes = backend(["PICKER"]);
    routes[`/api/inventory/stores/${S}/stock?productId=milk&productId=bread&productId=eggs`] = [403, { title: "Forbidden", status: 403 }];
    fakeBackend(routes);
    renderApp("/ops");

    expect(await screen.findByText("Stock is not available right now.")).toBeInTheDocument();
    expect(await screen.findByText("Bot 1: BUSY")).toBeInTheDocument(); // the map still works
  });
});
