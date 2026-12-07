import { ApiError, get } from "./client";

export type AssignmentStatus = "WAITING" | "ASSIGNED" | "AT_PICKUP" | "PICKED_UP" | "DELIVERED" | "CANCELLED";

/** courier-service's delivery job for one order. */
export type Assignment = {
  id: string;
  orderId: string;
  status: AssignmentStatus;
  courierId?: string;
  distanceMeters?: number;
  etaSeconds?: number;
  assignedAt?: string;
};

/** The courier job for an order, or null while courier-service has not seen the order yet. */
export async function assignmentForOrder(orderId: string): Promise<Assignment | null> {
  try {
    return await get<Assignment>(`/api/couriers/orders/${orderId}/assignment`);
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) return null;
    throw e;
  }
}

/** One online courier on the ops map. */
export type MapCourier = {
  courierId: string;
  name: string;
  vehicle: string;
  status: "AVAILABLE" | "BUSY";
  assignmentId?: string;
  lat: number;
  lng: number;
  distanceMeters: number;
  seenAt: string;
};

export type CourierStats = { available: number; busy: number; offline: number; waitingOrders: number; oldestWaitSeconds: number };

/** Every online courier around a point, free and busy, nearest first. */
export const courierMap = (lat: number, lng: number, radiusMeters = 5000) =>
  get<MapCourier[]>(`/api/couriers/map?lat=${lat}&lng=${lng}&radius=${radiusMeters}`);

export const courierStats = () => get<CourierStats>("/api/couriers/stats");
