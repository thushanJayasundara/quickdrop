import type { Price, Product } from "../api/catalog";
import type { ExpiringLot, StockLevel } from "../api/inventory";

/** At or below this many free items a product is "low": it may sell out before the next delivery. */
export const LOW_STOCK = 5;

export type Flag = "out" | "low" | "expired" | "expires-today" | "markdown";

export type StockRow = {
  product: Product;
  level?: StockLevel;
  price?: Price | null;
  /** The soonest-expiring lot with stock, if one expires within the horizon. */
  nextLot?: ExpiringLot;
  /** Items in lots that expire within the horizon (incl. expired ones). */
  expiringQuantity: number;
  flags: Flag[];
};

/**
 * Joins what four services know about each product into one row per product, and puts the rows
 * that need someone's attention first. Pure function: the screen only draws the result.
 */
export function buildStockRows(
  products: Product[], levels: StockLevel[], lots: ExpiringLot[], prices: Map<string, Price | null | undefined>,
): StockRow[] {
  const levelOf = new Map(levels.map((l) => [l.productId, l]));
  const rows = products.map((product): StockRow => {
    const level = levelOf.get(product.id);
    const own = lots.filter((l) => l.productId === product.id); // already soonest first
    const price = prices.get(product.id);
    const flags: Flag[] = [];
    if (level && level.available <= 0) flags.push("out");
    else if (level && level.available <= LOW_STOCK) flags.push("low");
    if (own.some((l) => l.daysLeft < 0)) flags.push("expired");
    else if (own.some((l) => l.daysLeft === 0)) flags.push("expires-today");
    if (price?.source === "MARKDOWN") flags.push("markdown");
    return {
      product, level, price, nextLot: own[0], flags,
      expiringQuantity: own.reduce((n, l) => n + l.quantity, 0),
    };
  });
  return rows.sort((a, b) => urgency(b) - urgency(a) || a.product.name.localeCompare(b.product.name));
}

const WEIGHT: Record<Flag, number> = { expired: 16, out: 8, "expires-today": 4, low: 2, markdown: 0 };
const urgency = (r: StockRow) => r.flags.reduce((n, f) => n + WEIGHT[f], 0);

export const FLAG_TEXT: Record<Flag, string> = {
  out: "sold out",
  low: "low",
  expired: "expired: remove",
  "expires-today": "expires today",
  markdown: "marked down",
};
