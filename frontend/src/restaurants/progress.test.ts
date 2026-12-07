import { describe as suite, expect, it } from "vitest";
import { describe, isFinished } from "./progress";
import type { RestaurantOrder } from "../api/restaurants";

const NOW = Date.parse("2026-12-07T10:05:00Z");
const order = (o: Partial<RestaurantOrder>): RestaurantOrder => ({
  id: "o", status: "PLACED", customerId: "c", venue: { id: "v", name: "Kuja Burger", lat: 0, lng: 0 },
  delivery: { address: "a", lat: 0, lng: 0 }, lines: [], distanceMeters: 500, subtotalCents: 0, deliveryFeeCents: 190,
  totalCents: 190, createdAt: "", updatedAt: "", version: 0, ...o,
});

suite("restaurant order progress", () => {
  it("tells the customer what is happening, with times", () => {
    expect(describe(order({}), NOW).text).toBe("Waiting for Kuja Burger to accept your order.");
    expect(describe(order({ status: "ACCEPTED", readyBy: "2026-12-07T10:15:00Z" }), NOW).text)
      .toBe("Kuja Burger is preparing your food. Ready in about 10 min.");
    expect(describe(order({ status: "ACCEPTED", readyBy: "2026-12-07T10:15:00Z", courier: { courierId: "c1", status: "ASSIGNED", etaSeconds: 240 } }), NOW).text)
      .toBe("Kuja Burger is preparing your food. Ready in about 10 min. A courier is on the way to the restaurant (about 4 min).");
    expect(describe(order({ status: "READY", courier: { courierId: "c1", status: "AT_PICKUP" } }), NOW).text)
      .toBe("Your food is ready. The courier is at the restaurant.");
    expect(describe(order({ status: "READY" }), NOW).text).toBe("Your food is ready. Finding a courier…");
  });

  it("explains a rejection and knows when an order is finished", () => {
    const rejected = order({ status: "CANCELLED", cancelledBy: "RESTAURANT", cancelReason: "out of buns" });
    expect(describe(rejected, NOW).text).toBe("Kuja Burger could not take the order: out of buns.");
    expect(isFinished(rejected)).toBe(true);
    expect(isFinished(order({ status: "PICKED_UP" }))).toBe(false);
  });
});
