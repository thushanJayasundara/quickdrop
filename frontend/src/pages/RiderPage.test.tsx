import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user, type Routes } from "../test/render";
import { FakeWebSocket } from "../test/fakeWebSocket";

const ME = "11111111-2222-4333-8444-555555555555";
const ASSIGNMENT = "a1a1a1a1-0000-4000-8000-000000000001";
const ORDER = "0dde0000-0000-4000-8000-000000000001";

const courier = (status: string) => ({ id: ME, name: "Aino", vehicle: "BIKE", status });
const offer = {
  assignmentId: ASSIGNMENT, orderId: ORDER, orderType: "RESTAURANT", pickupId: "p", pickupName: "Kuja Burger",
  pickup: { lat: 60.29, lng: 25.04 }, dropoff: { lat: 60.31, lng: 25.04 },
  toPickupMeters: 1300, toDropoffMeters: 2600, tripMeters: 3900, payCents: 612, currency: "EUR",
  expiresAt: new Date(Date.now() + 30_000).toISOString(), secondsLeft: 30,
};
const assigned = { id: ASSIGNMENT, orderId: ORDER, orderType: "RESTAURANT", status: "ASSIGNED", courierId: ME, payCents: 612, tripMeters: 3900 };

const rider = (extra: Routes): Routes => ({
  "/api/me": [200, user(["COURIER"])],
  "PUT /api/couriers/me/location": [204, undefined],
  ...extra,
});

describe("the rider screen", () => {
  beforeEach(() => FakeWebSocket.install());
  afterEach(() => vi.unstubAllGlobals());

  it("going online sends the vehicle", async () => {
    let sent: unknown;
    let online = false;
    fakeBackend(rider({
      "/api/couriers/me": () => (online ? [200, courier("AVAILABLE")] : [404, { title: "Not found" }]),
      "POST /api/couriers/me/online": (init) => { sent = JSON.parse(String(init?.body)); online = true; return [200, courier("AVAILABLE")]; },
      "/api/couriers/me/offer": [204, undefined],
    }));
    renderApp("/rider");

    await userEvent.selectOptions(await screen.findByRole("combobox", { name: "Vehicle" }), "SCOOTER");
    await userEvent.click(screen.getByRole("button", { name: "Go online" }));
    await waitFor(() => expect(sent).toEqual({ vehicle: "SCOOTER" }));
    expect(await screen.findByText("Waiting for orders")).toBeInTheDocument();
  });

  it("an offer shows the pay, the distances and a countdown", async () => {
    fakeBackend(rider({
      "/api/couriers/me": [200, courier("AVAILABLE")],
      "/api/couriers/me/offer": [200, offer],
    }));
    renderApp("/rider");

    const card = await screen.findByRole("region", { name: "New order offer" });
    expect(card).toHaveTextContent("6,12");
    expect(card).toHaveTextContent("3.9 km in total");
    expect(card).toHaveTextContent("To Kuja Burger1.3 km");
    expect(card).toHaveTextContent("To the customer2.6 km");
    expect(screen.getByRole("timer")).toHaveAccessibleName(/^(30|29) seconds left$/);
    expect(FakeWebSocket.last().url).toMatch(/\/ws\/tracking$/);
  });

  it("accepting takes the order and shows the delivery", async () => {
    let accepted = false;
    fakeBackend(rider({
      "/api/couriers/me": () => [200, courier(accepted ? "BUSY" : "AVAILABLE")],
      "/api/couriers/me/offer": () => (accepted ? [204, undefined] : [200, offer]),
      [`POST /api/couriers/me/offers/${ASSIGNMENT}/accept`]: () => { accepted = true; return [200, assigned]; },
      "/api/couriers/me/assignment": [200, assigned],
    }));
    renderApp("/rider");

    await userEvent.click(await screen.findByRole("button", { name: "Accept" }));
    await waitFor(() => expect(accepted).toBe(true));
    expect(await screen.findByRole("region", { name: "Your delivery" })).toHaveTextContent("Ride to the pickup.");
    expect(screen.getByRole("button", { name: "I'm at the pickup" })).toBeInTheDocument();
  });

  it("declining hands the order on", async () => {
    let declined = false;
    fakeBackend(rider({
      "/api/couriers/me": [200, courier("AVAILABLE")],
      "/api/couriers/me/offer": () => (declined ? [204, undefined] : [200, offer]),
      [`POST /api/couriers/me/offers/${ASSIGNMENT}/decline`]: () => { declined = true; return [204, undefined]; },
    }));
    renderApp("/rider");

    await userEvent.click(await screen.findByRole("button", { name: "Decline" }));
    expect(await screen.findByText("Waiting for orders")).toBeInTheDocument();
    expect(declined).toBe(true);
  });

  it("too late: the offer is closed, not an error to retry", async () => {
    fakeBackend(rider({
      "/api/couriers/me": [200, courier("AVAILABLE")],
      "/api/couriers/me/offer": [200, offer],
      [`POST /api/couriers/me/offers/${ASSIGNMENT}/accept`]: [410, { title: "Offer closed", detail: "the offer has expired" }],
    }));
    renderApp("/rider");

    await userEvent.click(await screen.findByRole("button", { name: "Accept" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("Too late: this order is no longer offered to you.");
  });

  it("a push makes the page fetch the new offer at once", async () => {
    let offered = false;
    fakeBackend(rider({
      "/api/couriers/me": [200, courier("AVAILABLE")],
      "/api/couriers/me/offer": () => (offered ? [200, offer] : [204, undefined]),
    }));
    renderApp("/rider");
    await screen.findByText("Waiting for orders");

    const ws = FakeWebSocket.last();
    ws.open();
    expect(ws.sent).toEqual([{ type: "watch-offers" }]);
    offered = true;
    ws.receive({ type: "offer", offer: { courierId: ME, state: "OPEN", assignmentId: ASSIGNMENT, orderId: ORDER } });
    expect(await screen.findByRole("region", { name: "New order offer" })).toBeInTheDocument();
  });

  it("is only for couriers", async () => {
    fakeBackend({ "/api/me": [200, user(["CUSTOMER"])] });
    renderApp("/rider");
    expect(await screen.findByText("Not for your role")).toBeInTheDocument();
  });
});
