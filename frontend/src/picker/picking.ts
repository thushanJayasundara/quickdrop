import { ApiError } from "../api/client";
import type { Order } from "../api/fulfillment";

/** An order older than this is late: the customer was promised a fast delivery. */
export const LATE_AFTER_MINUTES = 10;

export const shortId = (id: string) => id.slice(0, 8);
export const itemCount = (o: Order) => o.lines.reduce((n, l) => n + l.ordered, 0);
/** "1 item", "3 items". */
export const itemsLabel = (o: Order) => { const n = itemCount(o); return `${n} item${n === 1 ? "" : "s"}`; };

/** Turns a failed picker action into a sentence. 409 and 403 are normal on a busy shop floor. */
export function actionError(error: unknown): string {
  if (error instanceof ApiError && error.status === 409) return `Someone else changed this order first (${error.message}). Reloaded.`;
  if (error instanceof ApiError && error.status === 403) return "Another picker is working on this order.";
  return error instanceof Error ? error.message : "Something went wrong";
}
