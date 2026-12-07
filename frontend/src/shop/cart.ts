import { useReducer } from "react";

/** The cart lives in the page only: a reload empties it (a real shop would keep it server-side). */
export type CartLine = { productId: string; name: string; unitPriceCents: number; quantity: number };

type Action =
  | { type: "add"; productId: string; name: string; unitPriceCents: number }
  | { type: "remove"; productId: string }
  | { type: "clear" };

export const MAX_PER_PRODUCT = 20;

export function cartReducer(lines: CartLine[], action: Action): CartLine[] {
  switch (action.type) {
    case "add": {
      const line = lines.find((l) => l.productId === action.productId);
      if (!line) return [...lines, { productId: action.productId, name: action.name, unitPriceCents: action.unitPriceCents, quantity: 1 }];
      if (line.quantity >= MAX_PER_PRODUCT) return lines;
      return lines.map((l) => (l === line ? { ...l, quantity: l.quantity + 1 } : l));
    }
    case "remove":
      return lines
        .map((l) => (l.productId === action.productId ? { ...l, quantity: l.quantity - 1 } : l))
        .filter((l) => l.quantity > 0);
    case "clear":
      return [];
  }
}

/** Shown total only: the order uses catalog's price at checkout (fulfillment asks catalog again). */
export const cartTotal = (lines: CartLine[]) => lines.reduce((sum, l) => sum + l.unitPriceCents * l.quantity, 0);

export function useCart() {
  const [lines, dispatch] = useReducer(cartReducer, []);
  return {
    lines,
    total: cartTotal(lines),
    count: lines.reduce((n, l) => n + l.quantity, 0),
    quantityOf: (productId: string) => lines.find((l) => l.productId === productId)?.quantity ?? 0,
    add: (productId: string, name: string, unitPriceCents: number) => dispatch({ type: "add", productId, name, unitPriceCents }),
    remove: (productId: string) => dispatch({ type: "remove", productId }),
    clear: () => dispatch({ type: "clear" }),
  };
}
