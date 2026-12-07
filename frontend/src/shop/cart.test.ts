import { describe, expect, it } from "vitest";
import { cartReducer, cartTotal, MAX_PER_PRODUCT } from "./cart";

const milk = { type: "add" as const, productId: "milk", name: "Milk 1 l", unitPriceCents: 124 };
const bread = { type: "add" as const, productId: "bread", name: "Rye bread", unitPriceCents: 299 };

describe("cart", () => {
  it("adds, counts and totals in cents", () => {
    let lines = cartReducer([], milk);
    lines = cartReducer(lines, milk);
    lines = cartReducer(lines, bread);
    expect(lines.map((l) => [l.productId, l.quantity])).toEqual([["milk", 2], ["bread", 1]]);
    expect(cartTotal(lines)).toBe(2 * 124 + 299);
  });

  it("removing the last one drops the line", () => {
    const lines = cartReducer(cartReducer([], milk), { type: "remove", productId: "milk" });
    expect(lines).toEqual([]);
  });

  it("caps one product at a sensible amount", () => {
    let lines = cartReducer([], milk);
    for (let i = 0; i < 50; i++) lines = cartReducer(lines, milk);
    expect(lines[0].quantity).toBe(MAX_PER_PRODUCT);
  });
});
