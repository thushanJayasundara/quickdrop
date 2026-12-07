import { get } from "./client";

export type StockLevel = { productId: string; onHand: number; reserved: number; available: number };

/** A lot with stock left that expires soon. daysLeft: 0 = today, negative = already expired. */
export type ExpiringLot = { lotId: string; productId: string; quantity: number; expiresOn: string; daysLeft: number };

export const stockLevels = (storeId: string, productIds: string[]) =>
  get<StockLevel[]>(`/api/inventory/stores/${storeId}/stock?${productIds.map((id) => `productId=${id}`).join("&")}`);

export const expiringLots = (storeId: string, withinDays = 3) =>
  get<ExpiringLot[]>(`/api/inventory/stores/${storeId}/lots?expiringWithinDays=${withinDays}`);
