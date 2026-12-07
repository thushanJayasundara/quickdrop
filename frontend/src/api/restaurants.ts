import { get, post, api } from "./client";

// ------------------------------------------------------------------ venue-service

export type Venue = {
  id: string; name: string; cuisine: string; address: string;
  lat: number; lng: number; open: boolean; prepMinutes: number; version: number;
};
export type MenuItem = {
  id: string; name: string; description: string; category: string;
  priceCents: number; available: boolean; version: number;
};
export type VenueMenu = { venue: Venue; items: MenuItem[] };

export const listVenues = () => get<Venue[]>("/api/venues");
export const venueMenu = (id: string) => get<VenueMenu>(`/api/venues/${id}`);
/** The restaurants the kitchen user works at (claims pending staff invites first). */
export const myVenues = () => get<Venue[]>("/api/venues/mine");
export const setVenueOpen = (id: string, open: boolean) => api<Venue>("PUT", `/api/venues/${id}/open`, { open });
export const setItemAvailable = (venueId: string, itemId: string, available: boolean) =>
  api<MenuItem>("PATCH", `/api/venues/${venueId}/menu/${itemId}`, { available });

// ------------------------------------------------------------------ order-service

export type RestaurantOrderStatus = "PLACED" | "ACCEPTED" | "READY" | "PICKED_UP" | "DELIVERED" | "CANCELLED";
export type OrderLine = { menuItemId: string; name: string; unitPriceCents: number; quantity: number; lineTotalCents: number };
export type Address = { address: string; lat: number; lng: number };

export type RestaurantOrder = {
  id: string;
  status: RestaurantOrderStatus;
  customerId: string;
  venue: { id: string; name: string; lat: number; lng: number };
  delivery: Address;
  lines: OrderLine[];
  distanceMeters: number;
  subtotalCents: number;
  deliveryFeeCents: number;
  totalCents: number;
  createdAt: string;
  updatedAt: string;
  acceptedAt?: string;
  readyBy?: string;
  cancelReason?: string;
  cancelledBy?: "CUSTOMER" | "RESTAURANT" | "PLATFORM";
  courier?: { courierId: string; status: "ASSIGNED" | "AT_PICKUP"; etaSeconds?: number };
  version: number;
};

export type Basket = { venueId: string; items: { menuItemId: string; quantity: number }[]; delivery: Address };
export type Quote = {
  venueId: string; venueName: string; lines: OrderLine[]; distanceMeters: number;
  subtotalCents: number; deliveryFeeCents: number; totalCents: number;
};

const ORDERS = "/api/restaurant-orders";

/** The price preview: the server's prices and delivery fee, nothing saved. */
export const quoteBasket = (basket: Basket) => post<Quote>(`${ORDERS}/quote`, basket);
/** The client picks orderId: a retry after a lost answer returns the same order. */
export const placeRestaurantOrder = (orderId: string, basket: Basket) => post<RestaurantOrder>(ORDERS, { orderId, ...basket });
export const getRestaurantOrder = (id: string) => get<RestaurantOrder>(`${ORDERS}/${id}`);
export const myRestaurantOrders = () => get<RestaurantOrder[]>(`${ORDERS}/mine`);
export const cancelRestaurantOrder = (id: string, reason: string) => post<RestaurantOrder>(`${ORDERS}/${id}/cancel`, { reason });

// the kitchen
export const kitchenOrders = (venueId: string) => get<RestaurantOrder[]>(`${ORDERS}/venues/${venueId}`);
export const acceptOrder = (id: string) => post<RestaurantOrder>(`${ORDERS}/${id}/accept`);
export const markReady = (id: string) => post<RestaurantOrder>(`${ORDERS}/${id}/ready`);
export const handOverOrder = (id: string) => post<RestaurantOrder>(`${ORDERS}/${id}/hand-over`);
export const rejectOrder = (id: string, reason: string) => post<RestaurantOrder>(`${ORDERS}/${id}/reject`, { reason });
