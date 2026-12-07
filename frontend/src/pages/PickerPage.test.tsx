import { describe, expect, it } from "vitest";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user } from "../test/render";
import { VANTAA_1 } from "../shop/store";

const ME = user(["PICKER"]).subject;
const QUEUE = `/api/fulfillment/stores/${VANTAA_1.id}/queue`;
const ago = (min: number) => new Date(Date.now() - min * 60_000).toISOString();

const order = (id: string, status: string, createdAt: string, pickerId?: string) => ({
  id, storeId: VANTAA_1.id, customerId: "c", status, pickerId, version: 1, createdAt, updatedAt: createdAt,
  lines: [{ productId: "milk", location: "A-02-1", ordered: 2, picked: 0, short: false, name: "Milk 1 l", unitPriceCents: 249 }],
  subtotalCents: 498, chargedCents: 0,
});

describe("the picker queue", () => {
  it("lists orders to pick and bags waiting for a courier, and flags late ones", async () => {
    fakeBackend({
      "/api/me": [200, user(["PICKER"])],
      [QUEUE]: [200, [order("aaaaaaaa-0", "PLACED", ago(12)), order("bbbbbbbb-0", "PICKING", ago(3), "someone-else")]],
      [`${QUEUE}?status=PICKED,PACKED`]: [200, [order("cccccccc-0", "PACKED", ago(20))]],
    });
    renderApp("/picker");

    const toPick = (await screen.findByRole("heading", { name: "To pick (2)" })).parentElement!;
    expect(within(toPick).getByText("aaaaaaaa").closest("a")).toHaveTextContent(/late.*waiting/);
    expect(within(toPick).getByText("bbbbbbbb").closest("a")).toHaveTextContent("being picked");

    const atDoor = (await screen.findByRole("heading", { name: "Waiting for a courier (1)" })).parentElement!;
    expect(within(atDoor).getByText("cccccccc").closest("a")).toHaveAttribute("href", "/picker/orders/cccccccc-0");
  });

  it("'Pick next order' takes the oldest waiting order and opens it", async () => {
    let taken = "";
    fakeBackend({
      "/api/me": [200, user(["PICKER"])],
      [QUEUE]: [200, [order("aaaaaaaa-0", "PLACED", ago(4)), order("dddddddd-0", "PLACED", ago(1))]],
      [`${QUEUE}?status=PICKED,PACKED`]: [200, []],
      "POST /api/fulfillment/orders/aaaaaaaa-0/start-picking": () => { taken = "aaaaaaaa-0"; return [200, order("aaaaaaaa-0", "PICKING", ago(4), ME)]; },
      "/api/fulfillment/orders/aaaaaaaa-0": () => [200, order("aaaaaaaa-0", "PICKING", ago(4), ME)],
      "/api/fulfillment/orders/aaaaaaaa-0/pick-list": [200, [{ productId: "milk", location: "A-02-1", quantity: 2 }]],
    });
    renderApp("/picker");

    await userEvent.click(await screen.findByRole("button", { name: "Pick next order" }));

    expect(taken).toBe("aaaaaaaa-0");
    expect(await screen.findByText("A-02-1")).toBeInTheDocument(); // now on the pick screen
  });

  it("losing the race for an order says so instead of failing silently", async () => {
    fakeBackend({
      "/api/me": [200, user(["PICKER"])],
      [QUEUE]: [200, [order("aaaaaaaa-0", "PLACED", ago(4))]],
      [`${QUEUE}?status=PICKED,PACKED`]: [200, []],
      "POST /api/fulfillment/orders/aaaaaaaa-0/start-picking": [409, { title: "Conflict", status: 409, detail: "invalid transition" }],
    });
    renderApp("/picker");

    await userEvent.click(await screen.findByRole("button", { name: "Pick next order" }));

    expect(await screen.findByText(/Someone else changed this order first/)).toBeInTheDocument();
  });

  it("customers cannot open the picker screen", async () => {
    fakeBackend({ "/api/me": [200, user(["CUSTOMER"])] });
    renderApp("/picker");
    expect(await screen.findByText("Not for your role")).toBeInTheDocument();
  });
});
