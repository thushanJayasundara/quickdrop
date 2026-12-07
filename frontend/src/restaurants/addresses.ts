import type { Address } from "../api/restaurants";

/**
 * Demo delivery addresses near the three demo areas (a real app would geocode what the customer
 * types). The fee depends on the distance from the restaurant, so they are at different distances.
 */
export const DEMO_ADDRESSES: Address[] = [
  { address: "Kielotie 7, Vantaa", lat: 60.2895, lng: 25.036 },
  { address: "Peltolantie 2, Vantaa", lat: 60.2988, lng: 25.0451 },
  { address: "Jokiniementie 8, Vantaa", lat: 60.3046, lng: 25.0525 },
  { address: "Vanha Porvoontie 40, Vantaa", lat: 60.2861, lng: 25.0735 },
  { address: "Helsinginkatu 25, Helsinki", lat: 60.1874, lng: 24.9452 },
  { address: "Sörnäisten rantatie 9, Helsinki", lat: 60.1822, lng: 24.9607 },
  { address: "Itätuulentie 6, Espoo", lat: 60.1781, lng: 24.8102 },
  { address: "Länsituulentie 4, Espoo", lat: 60.1747, lng: 24.7978 },
];

/** Straight-line distance in metres (haversine), good enough to pick the nearest address. */
export function metersBetween(a: { lat: number; lng: number }, b: { lat: number; lng: number }): number {
  const rad = Math.PI / 180;
  const dLat = (b.lat - a.lat) * rad;
  const dLng = (b.lng - a.lng) * rad;
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(a.lat * rad) * Math.cos(b.lat * rad) * Math.sin(dLng / 2) ** 2;
  return 2 * 6_371_000 * Math.asin(Math.sqrt(h));
}

/** The demo address closest to a place: the restaurant page starts with one it can deliver to. */
export function nearestAddressIndex(to: { lat: number; lng: number }): number {
  let best = 0;
  DEMO_ADDRESSES.forEach((a, i) => {
    if (metersBetween(a, to) < metersBetween(DEMO_ADDRESSES[best], to)) best = i;
  });
  return best;
}
