import { describe, expect, it } from "vitest";
import { buildStockRows, LOW_STOCK } from "./stockRows";
import type { Price } from "../api/catalog";

const product = (id: string, name: string) => ({ id, sku: id, name, category: "x" });
const level = (productId: string, available: number) => ({ productId, onHand: available + 1, reserved: 1, available });
const lot = (productId: string, daysLeft: number, quantity = 2) =>
  ({ lotId: `${productId}-${daysLeft}`, productId, quantity, expiresOn: "2026-12-07", daysLeft });
const price = (productId: string, source: string) => ({ productId, source, priceCents: 100 }) as Price;

describe("buildStockRows", () => {
  it("flags what needs attention and puts it first", () => {
    const rows = buildStockRows(
      [product("a", "Apples"), product("b", "Bread"), product("m", "Milk"), product("y", "Yoghurt")],
      [level("a", 40), level("b", 0), level("m", LOW_STOCK), level("y", 20)],
      [lot("y", -1, 3), lot("m", 0), lot("m", 2, 5)],
      new Map([["m", price("m", "MARKDOWN")], ["a", price("a", "BASE")]]),
    );

    expect(rows.map((r) => [r.product.name, r.flags])).toEqual([
      ["Yoghurt", ["expired"]],
      ["Bread", ["out"]],
      ["Milk", ["low", "expires-today", "markdown"]],
      ["Apples", []],
    ]);
    const milk = rows.find((r) => r.product.id === "m")!;
    expect(milk.nextLot?.daysLeft).toBe(0);
    expect(milk.expiringQuantity).toBe(7);
  });

  it("a product inventory does not know yet has no stock flags", () => {
    const [row] = buildStockRows([product("n", "New")], [], [], new Map());
    expect(row.level).toBeUndefined();
    expect(row.flags).toEqual([]);
  });
});
