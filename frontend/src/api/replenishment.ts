import { get, post } from "./client";

export type PurchaseOrderStatus = "SUGGESTED" | "ORDERED" | "RECEIVED" | "CANCELLED";

/** A reorder: SUGGESTED by the forecast, ORDERED once a buyer approves it. */
export type PurchaseOrder = {
  id: string;
  storeId: string;
  productId: string;
  quantity: number;
  status: PurchaseOrderStatus;
  reason: string;
  decidedBy?: string | null;
  receivedQuantity?: number | null;
  version: number;
  createdAt: string;
  updatedAt: string;
};

export const purchaseOrders = (storeId: string, status?: PurchaseOrderStatus) =>
  get<PurchaseOrder[]>(`/api/replenishment/stores/${storeId}/purchase-orders${status ? `?status=${status}` : ""}`);

/** Buyers only (ADMIN). The quantity can be changed on approval; without one the suggestion stands. */
export const approvePurchaseOrder = (id: string) => post<PurchaseOrder>(`/api/replenishment/purchase-orders/${id}/approve`);
export const cancelPurchaseOrder = (id: string) => post<PurchaseOrder>(`/api/replenishment/purchase-orders/${id}/cancel`);
