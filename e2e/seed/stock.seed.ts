import { readFileSync } from "node:fs";
import { expect, test } from "@playwright/test";
import { apiPost, daysFromNow, loggedIn, USERS } from "../tests/helpers";

/**
 * Fills the shelves of every demo dark store, through the real inventory API as the admin:
 * every delivery goes into the stock ledger as a lot with its own best-before date, exactly
 * like a delivery from a supplier.
 *
 *   npm run seed        (safe to run again: it only tops up what is missing)
 *
 * The stores and products themselves come from the services' migrations
 * (infra/seed/generate.py writes those and seed/stock.json from one list).
 */
type Seed = {
  stores: { id: string; name: string }[];
  products: { productId: string; name: string; category: string; shelfLifeDays: number; target: number }[];
};
const seed = JSON.parse(readFileSync(new URL("./stock.json", import.meta.url), "utf8")) as Seed;

/** Categories with markdown rules: a small lot of these expires tomorrow, so the shop shows markdowns. */
const MARKDOWN_CATEGORIES = new Set(["dairy", "bakery", "meat-fish", "fruit-veg"]);
const SHORT_DATED_PER_STORE = 3;

test("fill the shelves of every demo store", async ({ browser }) => {
  test.setTimeout(5 * 60_000);
  const admin = await loggedIn(browser, USERS.admin);
  const ids = seed.products.map((p) => p.productId);

  for (const [storeIndex, store] of seed.stores.entries()) {
    const query = ids.map((id) => `productId=${id}`).join("&");
    const levelsRes = await admin.request.get(`/api/inventory/stores/${store.id}/stock?${query}`);
    expect(levelsRes.status(), `stock of ${store.name}: ${await levelsRes.text()}`).toBe(200);
    const onHand = new Map(((await levelsRes.json()) as { productId: string; onHand: number }[]).map((l) => [l.productId, l.onHand]));

    const lotsRes = await admin.request.get(`/api/inventory/stores/${store.id}/lots?expiringWithinDays=1`);
    expect(lotsRes.status(), `lots of ${store.name}`).toBe(200);
    const shortDated = new Set(((await lotsRes.json()) as { productId: string }[]).map((l) => l.productId));

    let delivered = 0;
    let lots = 0;
    for (const p of seed.products) {
      const missing = p.target - (onHand.get(p.productId) ?? 0);
      if (missing > 0) {
        // fresh stock: a full shelf life, minus a day or two of transport
        const days = Math.max(2, p.shelfLifeDays - 1);
        await apiPost(admin, `/api/inventory/stores/${store.id}/deliveries`,
          { productId: p.productId, quantity: missing, expiresOn: daysFromNow(days) });
        delivered += missing;
        lots++;
      }
    }

    // A few short-dated lots, different products in each store, so the markdown flow has work:
    // inventory's expiry scan emits LotNearExpiry, catalog marks the price down.
    const candidates = seed.products.filter((p) => MARKDOWN_CATEGORIES.has(p.category) && p.shelfLifeDays >= 3);
    for (let i = 0; i < SHORT_DATED_PER_STORE; i++) {
      const p = candidates[(storeIndex * SHORT_DATED_PER_STORE + i) % candidates.length];
      if (shortDated.has(p.productId)) continue; // one is already there: do not pile them up
      await apiPost(admin, `/api/inventory/stores/${store.id}/deliveries`,
        { productId: p.productId, quantity: 3, expiresOn: daysFromNow(1) });
      delivered += 3;
      lots++;
    }

    console.log(`${store.name}: ${lots} deliveries, ${delivered} items`);
  }
});
