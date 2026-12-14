import { ApiError, api, get, post } from "./client";

export type AssignmentStatus = "WAITING" | "OFFERED" | "ASSIGNED" | "AT_PICKUP" | "PICKED_UP" | "DELIVERED" | "CANCELLED";

type Point = { lat: number; lng: number };

/** courier-service's delivery job for one order. */
export type Assignment = {
  id: string;
  orderId: string;
  orderType?: "GROCERY" | "RESTAURANT";
  status: AssignmentStatus;
  courierId?: string;
  pickupId?: string;
  pickup?: Point;
  dropoff?: Point;
  distanceMeters?: number;
  etaSeconds?: number;
  payCents?: number;
  tripMeters?: number;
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

// ------------------------------------------------------------------ the courier's own app ("me" = the logged-in courier)

export type Vehicle = "BIKE" | "SCOOTER" | "CAR";

export type Courier = {
  id: string;
  name: string;
  vehicle: Vehicle;
  status: "OFFLINE" | "AVAILABLE" | "BUSY";
  assignmentId?: string;
  position?: Point & { seenAt: string };
};

/** An order offered to me: what I would earn, how far I would ride, how long I have to decide. */
export type Offer = {
  assignmentId: string;
  orderId: string;
  orderType: "GROCERY" | "RESTAURANT";
  pickupId: string;
  pickupName?: string;
  pickup: Point;
  dropoff?: Point;
  toPickupMeters: number;
  /** 0 when the customer's address is not known yet (grocery orders) */
  toDropoffMeters: number;
  tripMeters: number;
  payCents: number;
  currency: string;
  expiresAt: string;
  /** counted by the server, so a phone with a wrong clock still counts down right */
  secondsLeft: number;
};

/** Me as a courier, or null if I never went online (courier-service does not know me yet). */
export async function myCourier(): Promise<Courier | null> {
  try {
    return await get<Courier>("/api/couriers/me");
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) return null;
    throw e;
  }
}

export const goOnline = (vehicle: Vehicle) => post<Courier>("/api/couriers/me/online", { vehicle });
export const goOffline = () => post<Courier>("/api/couriers/me/offline");
export const sendLocation = (lat: number, lng: number) => api<void>("PUT", "/api/couriers/me/location", { lat, lng });

/** The order offered to me right now, or null (the server answers 204). */
export async function myOffer(): Promise<Offer | null> {
  return (await get<Offer | undefined>("/api/couriers/me/offer")) ?? null;
}

export const acceptOffer = (assignmentId: string) => post<Assignment>(`/api/couriers/me/offers/${assignmentId}/accept`);
export const declineOffer = (assignmentId: string) => post<void>(`/api/couriers/me/offers/${assignmentId}/decline`);

/** My active delivery, or null. */
export async function myAssignment(): Promise<Assignment | null> {
  try {
    return await get<Assignment>("/api/couriers/me/assignment");
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) return null;
    throw e;
  }
}

export const arrivedAtPickup = (assignmentId: string) => post<Assignment>(`/api/couriers/me/assignments/${assignmentId}/arrived`);
export const delivered = (assignmentId: string) => post<Assignment>(`/api/couriers/me/assignments/${assignmentId}/delivered`);

/** The offer is gone (taken by the deadline, cancelled, or now someone else's): 403, 409 or 410. */
export const offerClosed = (e: unknown) => e instanceof ApiError && [403, 409, 410].includes(e.status);
