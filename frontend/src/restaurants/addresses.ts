import type { Address } from "../api/restaurants";

/**
 * Demo delivery addresses around Tikkurila (a real app would geocode what the customer types).
 * The fee depends on the distance from the restaurant, so they are at different distances.
 */
export const DEMO_ADDRESSES: Address[] = [
  { address: "Kielotie 7, Vantaa", lat: 60.2895, lng: 25.036 },
  { address: "Peltolantie 2, Vantaa", lat: 60.2988, lng: 25.0451 },
  { address: "Jokiniementie 8, Vantaa", lat: 60.3046, lng: 25.0525 },
  { address: "Vanha Porvoontie 40, Vantaa", lat: 60.2861, lng: 25.0735 },
];
