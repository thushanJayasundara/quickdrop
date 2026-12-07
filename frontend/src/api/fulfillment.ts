import { get, post } from "./client";

export type OrderLine = {
  productId: string;
  location: string;
  ordered: number;
  picked: number;
  short: boolean;
  name: string;
  unitPriceCents: number;
};

export type Order = {
  id: string;
  storeId: string;
  customerId: string;
  status: "PLACED" | "PICKING" | "PICKED" | "PACKED" | "HANDED_OVER" | "CANCELLED";
  pickerId?: string;
  courierId?: string;
  cancelReason?: string;
  version: number;
  createdAt: string;
  updatedAt: string;
  lines: OrderLine[];
  subtotalCents: number;
  chargedCents: number;
};

export type NewOrder = { orderId: string; storeId: string; lines: { productId: string; quantity: number }[] };

/**
 * The client picks the order id. If the answer is lost (network blip) and the customer taps
 * again, fulfillment recognises the same id and does not create a second order.
 */
export const placeOrder = (order: NewOrder) => post<Order>("/api/fulfillment/orders", order);
export const getOrder = (id: string) => get<Order>(`/api/fulfillment/orders/${id}`);
export const cancelOrder = (id: string, reason: string) => post<Order>(`/api/fulfillment/orders/${id}/cancel`, { reason });

// --- picker screen ----------------------------------------------------------------------------

/** One stop on the walk through the store: what is still left of a line. */
export type PickTask = { productId: string; location: string; quantity: number };

export type OrderStatus = Order["status"];

/** Open orders of a store, oldest first. No statuses = still to pick (PLACED, PICKING). */
export const storeQueue = (storeId: string, statuses?: OrderStatus[]) =>
  get<Order[]>(`/api/fulfillment/stores/${storeId}/queue${statuses?.length ? `?status=${statuses.join(",")}` : ""}`);

/** What is left to pick, in walking order (the server knows the shelf layout). */
export const pickList = (id: string) => get<PickTask[]>(`/api/fulfillment/orders/${id}/pick-list`);

export const startPicking = (id: string) => post<Order>(`/api/fulfillment/orders/${id}/start-picking`);
export const pickItems = (id: string, productId: string, quantity: number) =>
  post<Order>(`/api/fulfillment/orders/${id}/picks`, { productId, quantity });
/** The shelf is empty or the item is damaged: close the line with what is already in the bag. */
export const markShort = (id: string, productId: string) => post<Order>(`/api/fulfillment/orders/${id}/shorts`, { productId });
export const finishPicking = (id: string) => post<Order>(`/api/fulfillment/orders/${id}/finish-picking`);
export const packOrder = (id: string) => post<Order>(`/api/fulfillment/orders/${id}/pack`);
export const handOver = (id: string, courierId: string) => post<Order>(`/api/fulfillment/orders/${id}/hand-over`, { courierId });
