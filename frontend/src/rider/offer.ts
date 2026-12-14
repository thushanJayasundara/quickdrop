/** Small pure helpers for the rider screen (unit tested). */

/** "650 m" below a kilometre, "1.3 km" above (one decimal is plenty on a bike). */
export function formatDistance(meters: number): string {
  if (meters < 1000) return `${Math.round(meters / 10) * 10} m`;
  return `${(meters / 1000).toFixed(1)} km`;
}

/** Whole seconds until the deadline, never below 0. */
export function secondsUntil(deadlineMs: number, nowMs: number): number {
  return Math.max(0, Math.ceil((deadlineMs - nowMs) / 1000));
}

/**
 * The deadline on THIS device's clock. The server sends both expiresAt and secondsLeft;
 * secondsLeft wins, so a phone whose clock is off still counts down right.
 */
export function localDeadline(secondsLeft: number, receivedAtMs: number): number {
  return receivedAtMs + secondsLeft * 1000;
}

/** The demo areas: the three dark stores. A laptop's real GPS is rarely near them. */
export const DEMO_AREAS = [
  { id: "vantaa", label: "Tikkurila (Vantaa-1)", lat: 60.2925, lng: 25.0440 },
  { id: "kallio", label: "Kallio (Helsinki-1)", lat: 60.1841, lng: 24.9510 },
  { id: "tapiola", label: "Tapiola (Espoo-1)", lat: 60.1757, lng: 24.8054 },
] as const;

export type DemoAreaId = (typeof DEMO_AREAS)[number]["id"];
