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
