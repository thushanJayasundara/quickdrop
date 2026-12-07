import { describe, expect, it } from "vitest";
import { DEMO_ADDRESSES, metersBetween, nearestAddressIndex } from "./addresses";

describe("demo addresses", () => {
  it("measures city distances", () => {
    // Tikkurila to Kallio: about 12.9 km as the crow flies (too far for one restaurant delivery, max 8 km)
    const d = metersBetween({ lat: 60.2925, lng: 25.044 }, { lat: 60.1841, lng: 24.951 });
    expect(d).toBeGreaterThan(12_500);
    expect(d).toBeLessThan(13_300);
  });

  it("starts each restaurant with an address in its own area", () => {
    expect(DEMO_ADDRESSES[nearestAddressIndex({ lat: 60.2941, lng: 25.0412 })].address).toMatch(/Vantaa$/);  // Kuja Burger
    expect(DEMO_ADDRESSES[nearestAddressIndex({ lat: 60.1863, lng: 24.9531 })].address).toMatch(/Helsinki$/);         // Kallio Grill House
    expect(DEMO_ADDRESSES[nearestAddressIndex({ lat: 60.1769, lng: 24.8061 })].address).toMatch(/Espoo$/);            // Tapiola Thai
  });
});
