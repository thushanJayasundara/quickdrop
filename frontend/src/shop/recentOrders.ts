/**
 * The orders placed from this browser, so the customer can find them again (there is no
 * "my orders" list in fulfillment yet). A convenience only: storage can be empty or blocked.
 */
const KEY = "quickdrop.recentOrders";

export function recentOrders(): string[] {
  try {
    return JSON.parse(localStorage.getItem(KEY) ?? "[]") as string[];
  } catch {
    return [];
  }
}

export function rememberOrder(id: string) {
  try {
    localStorage.setItem(KEY, JSON.stringify([id, ...recentOrders().filter((o) => o !== id)].slice(0, 5)));
  } catch {
    // private mode or full storage: fine, the order exists anyway
  }
}
