import { describe, expect, it } from "vitest";
import { formatDistance, localDeadline, secondsUntil } from "./offer";

describe("rider helpers", () => {
  it("shows metres below a kilometre and one decimal above", () => {
    expect(formatDistance(646)).toBe("650 m");
    expect(formatDistance(1000)).toBe("1.0 km");
    expect(formatDistance(3946)).toBe("3.9 km");
  });

  it("counts down in whole seconds and stops at zero", () => {
    expect(secondsUntil(10_000, 0)).toBe(10);
    expect(secondsUntil(10_000, 9_001)).toBe(1);
    expect(secondsUntil(10_000, 12_000)).toBe(0);
  });

  it("trusts the server's seconds left, not the phone's clock", () => {
    expect(localDeadline(30, 5_000)).toBe(35_000);
  });
});
