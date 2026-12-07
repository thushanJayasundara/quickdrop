import type { RestaurantOrder } from "../api/restaurants";
import { minutesUntil } from "../util/time";

export const STEPS = [
  { key: "PLACED", label: "Placed" },
  { key: "ACCEPTED", label: "Preparing" },
  { key: "READY", label: "Ready" },
  { key: "PICKED_UP", label: "On the way" },
  { key: "DELIVERED", label: "Delivered" },
] as const;

/**
 * What the customer reads about their restaurant order: the current step and one sentence.
 * Pure function of the order, so every wording rule is a unit test.
 */
export function describe(o: RestaurantOrder, now = Date.now()): { step: string; text: string } {
  const courier = o.courier;
  const eta = courier?.etaSeconds ? Math.max(1, Math.round(courier.etaSeconds / 60)) : undefined;
  const courierText = !courier ? "" : courier.status === "AT_PICKUP"
    ? " The courier is at the restaurant."
    : ` A courier is on the way to the restaurant${eta ? ` (about ${eta} min)` : ""}.`;

  switch (o.status) {
    case "PLACED":
      return { step: "PLACED", text: `Waiting for ${o.venue.name} to accept your order.` };
    case "ACCEPTED": {
      const left = o.readyBy ? minutesUntil(o.readyBy, 0, now) : undefined;
      const ready = left === undefined ? "" : left > 0 ? ` Ready in about ${left} min.` : " Almost ready.";
      return { step: "ACCEPTED", text: `${o.venue.name} is preparing your food.${ready}${courierText}` };
    }
    case "READY":
      return { step: "READY", text: `Your food is ready.${courierText || " Finding a courier…"}` };
    case "PICKED_UP":
      return { step: "PICKED_UP", text: "Your courier has the food and is on the way to you." };
    case "DELIVERED":
      return { step: "DELIVERED", text: "Delivered. Enjoy your meal!" };
    case "CANCELLED":
      return {
        step: "CANCELLED",
        text: o.cancelledBy === "RESTAURANT"
          ? `${o.venue.name} could not take the order: ${o.cancelReason}.`
          : `Cancelled: ${o.cancelReason}.`,
      };
  }
}

export const isFinished = (o: RestaurantOrder) => o.status === "DELIVERED" || o.status === "CANCELLED";
