import { ApiError, get } from "./client";

export type Product = { id: string; sku: string; name: string; category: string; shelfLifeDays?: number };

/** source: BASE, CAMPAIGN or MARKDOWN (near expiry). wasPriceCents = the EU "was" price for a discount. */
export type Price = {
  storeId: string;
  productId: string;
  name: string;
  priceCents: number;
  basePriceCents: number;
  source: string;
  label: string;
  wasPriceCents?: number | null;
};

export const listProducts = () => get<Product[]>("/api/catalog/products");

/** null when the store does not sell the product (catalog answers 404). */
export function priceIn(storeId: string, productId: string): Promise<Price | null> {
  return get<Price>(`/api/catalog/stores/${storeId}/products/${productId}/price`).catch((e) =>
    e instanceof ApiError && e.status === 404 ? null : Promise.reject(e),
  );
}
