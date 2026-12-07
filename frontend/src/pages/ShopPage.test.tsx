import { beforeEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user, type Routes } from "../test/render";
import { FakeWebSocket } from "../test/fakeWebSocket";

const STORE = "11111111-1111-1111-1111-111111111111";
const MILK = "22222222-2222-2222-2222-222222222222";
const BREAD = "33333333-3333-3333-3333-333333333333";
const EGGS = "44444444-4444-4444-4444-444444444444";

const catalog: Routes = {
  "/api/me": [200, user(["CUSTOMER"])],
  "/api/catalog/products": [200, [
    { id: MILK, sku: "MILK-1L", name: "Milk 1 l", category: "dairy" },
    { id: BREAD, sku: "RYE-500", name: "Rye bread 500 g", category: "bakery" },
    { id: EGGS, sku: "EGGS-6", name: "Eggs 6", category: "dairy" },
  ]],
  [`/api/catalog/stores/${STORE}/products/${MILK}/price`]: [200, {
    storeId: STORE, productId: MILK, name: "Milk 1 l", priceCents: 124, basePriceCents: 249,
    source: "MARKDOWN", label: "-50 % best before soon", wasPriceCents: 249,
  }],
  [`/api/catalog/stores/${STORE}/products/${BREAD}/price`]: [200, {
    storeId: STORE, productId: BREAD, name: "Rye bread 500 g", priceCents: 299, basePriceCents: 299, source: "BASE", label: "base price",
  }],
  [`/api/catalog/stores/${STORE}/products/${EGGS}/price`]: [404, { title: "Not found", status: 404, detail: "not sold here" }],
};

const norm = (s: string | null | undefined) => (s ?? "").replace(/\s/g, " ");

describe("the shop", () => {
  beforeEach(() => {
    FakeWebSocket.install();
    localStorage.clear();
  });

  it("shows what the store sells, with markdowns and the was price", async () => {
    fakeBackend({ ...catalog });
    renderApp("/shop");

    const milk = (await screen.findByRole("heading", { name: "Milk 1 l" })).closest("article")!;
    expect(norm(milk.textContent)).toContain("1,24 €");
    expect(norm(within(milk as HTMLElement).getByText(/2,49/).textContent)).toContain("2,49 €");
    expect(milk.textContent).toContain("-50 % best before soon");
    expect(await screen.findByRole("heading", { name: "Rye bread 500 g" })).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "Eggs 6" })).not.toBeInTheDocument(); // not sold here
  });

  it("checkout sends the cart with a client-chosen order id and opens the order page", async () => {
    document.cookie = "XSRF-TOKEN=csrf-1; path=/";
    let sent: { orderId: string; storeId: string; lines: unknown[] } | undefined;
    const fetch = fakeBackend({
      ...catalog,
      "POST /api/fulfillment/orders": (init) => {
        sent = JSON.parse(String(init!.body));
        return [201, { id: sent!.orderId, status: "PLACED", lines: [], subtotalCents: 547, chargedCents: 0 }];
      },
    });
    // the order page loads the order afterwards
    const real = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (input, init) =>
      String(input).startsWith("/api/fulfillment/orders/")
        ? new Response(JSON.stringify({ id: sent!.orderId, status: "PLACED", lines: [], subtotalCents: 547, chargedCents: 0 }), { status: 200 })
        : real(input, init));
    renderApp("/shop");

    await userEvent.click(await screen.findByRole("button", { name: "Add Milk 1 l" }));
    await userEvent.click(screen.getByRole("button", { name: "Add Milk 1 l" }));
    await userEvent.click(screen.getByRole("button", { name: "Add Rye bread 500 g" }));
    const cart = screen.getByRole("complementary", { name: "Cart" });
    expect(norm(cart.textContent)).toContain("5,47 €"); // 2 × 1,24 + 2,99

    await userEvent.click(within(cart).getByRole("button", { name: "Place order" }));

    await waitFor(() => expect(sent).toBeDefined());
    expect(sent!.storeId).toBe(STORE);
    expect(sent!.orderId).toMatch(/^[0-9a-f-]{36}$/);
    expect(sent!.lines).toEqual([{ productId: MILK, quantity: 2 }, { productId: BREAD, quantity: 1 }]);
    const post = fetch.mock.calls.find(([, init]) => init?.method === "POST");
    expect((post![1]!.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBe("csrf-1");
    expect(await screen.findByRole("heading", { name: `Order ${sent!.orderId.slice(0, 8)}` })).toBeInTheDocument();
  });

  it("a refused order explains why and keeps the cart", async () => {
    fakeBackend({
      ...catalog,
      "POST /api/fulfillment/orders": [409, { title: "Conflict", status: 409, detail: "not enough stock for Milk 1 l" }],
    });
    renderApp("/shop");

    await userEvent.click(await screen.findByRole("button", { name: "Add Milk 1 l" }));
    await userEvent.click(screen.getByRole("button", { name: "Place order" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("not enough stock for Milk 1 l");
    expect(screen.getByLabelText("Milk 1 l in cart")).toHaveTextContent("1");
  });

  it("a lost answer is retried with the same order id (no double order)", async () => {
    const ids: string[] = [];
    let calls = 0;
    vi.spyOn(console, "error").mockImplementation(() => {});
    const fetch = fakeBackend({ ...catalog });
    const real = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (input, init) => {
      if (init?.method === "POST") {
        ids.push(JSON.parse(String(init.body)).orderId);
        if (calls++ === 0) throw new TypeError("network down");
        return new Response(JSON.stringify({ id: ids[0], status: "PLACED", lines: [], subtotalCents: 124, chargedCents: 0 }), { status: 201 });
      }
      return real(input, init);
    });
    renderApp("/shop");

    await userEvent.click(await screen.findByRole("button", { name: "Add Milk 1 l" }));
    await userEvent.click(screen.getByRole("button", { name: "Place order" }));
    await screen.findByRole("alert");
    await userEvent.click(screen.getByRole("button", { name: "Place order" }));

    await waitFor(() => expect(ids).toHaveLength(2));
    expect(ids[1]).toBe(ids[0]);
  });

  it("another store has its own prices, and switching empties the cart", async () => {
    const KALLIO = "5eed0001-0000-4000-8000-000000000002";
    fakeBackend({
      ...catalog,
      [`/api/catalog/stores/${KALLIO}/products/${MILK}/price`]: [200, {
        storeId: KALLIO, productId: MILK, name: "Milk 1 l", priceCents: 269, basePriceCents: 269, source: "BASE", label: "base price",
      }],
    });
    renderApp("/shop");

    await userEvent.click(await screen.findByRole("button", { name: "Add Milk 1 l" }));
    expect(screen.getByLabelText("Milk 1 l in cart")).toHaveTextContent("1");

    await userEvent.selectOptions(screen.getByRole("combobox", { name: /Store/ }), KALLIO);

    expect(await screen.findByRole("heading", { name: "Groceries from Helsinki-1 (Kallio)" })).toBeInTheDocument();
    expect(await screen.findByText("2,69 €")).toBeInTheDocument();
    expect(screen.getByText("Your cart is empty.")).toBeInTheDocument();
    expect(screen.queryByText("Rye bread 500 g")).not.toBeInTheDocument(); // not priced in Kallio: not shown
    expect(localStorage.getItem("quickdrop.store")).toBe(KALLIO);
  });
});
