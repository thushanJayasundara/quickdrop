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
