/** Whole minutes from an ISO time until now (never negative). */
export function minutesSince(iso: string, now = Date.now()): number {
  const t = Date.parse(iso);
  return Number.isNaN(t) ? 0 : Math.max(0, Math.floor((now - t) / 60_000));
}

/** Whole minutes from now until an ISO time plus some seconds (never negative, rounded up). */
export function minutesUntil(iso: string, plusSeconds = 0, now = Date.now()): number {
  const t = Date.parse(iso);
  return Number.isNaN(t) ? 0 : Math.max(0, Math.ceil((t + plusSeconds * 1000 - now) / 60_000));
}

/** A wait for people: "7 min", "3 h 5 min", "2 d 4 h". Orders forgotten overnight stay readable. */
export function formatMinutes(min: number): string {
  if (min < 60) return `${min} min`;
  if (min < 24 * 60) return `${Math.floor(min / 60)} h ${min % 60} min`;
  return `${Math.floor(min / (24 * 60))} d ${Math.floor((min % (24 * 60)) / 60)} h`;
}
