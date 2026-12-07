import { describe, expect, it } from "vitest";
import { formatMinutes, minutesSince, minutesUntil } from "./time";

const NOW = Date.parse("2026-12-07T10:00:00Z");

describe("time helpers", () => {
  it("counts whole minutes since", () => {
    expect(minutesSince("2026-12-07T09:52:30Z", NOW)).toBe(7);
    expect(minutesSince("2026-12-07T10:05:00Z", NOW)).toBe(0); // clock skew: never negative
    expect(minutesSince("nonsense", NOW)).toBe(0);
  });

  it("counts minutes until, rounded up", () => {
    expect(minutesUntil("2026-12-07T09:58:00Z", 270, NOW)).toBe(3); // 2.5 min left -> 3
    expect(minutesUntil("2026-12-07T09:50:00Z", 60, NOW)).toBe(0);
  });
});

describe("formatMinutes", () => {
  it("switches to hours and days for long waits", () => {
    expect(formatMinutes(7)).toBe("7 min");
    expect(formatMinutes(185)).toBe("3 h 5 min");
    expect(formatMinutes(1314)).toBe("21 h 54 min");
    expect(formatMinutes(3125)).toBe("2 d 4 h");
  });
});
