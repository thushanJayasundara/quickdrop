import { useState } from "react";
import { Link, useNavigate } from "react-router";
import { useQueries, useQuery } from "@tanstack/react-query";
import { listProducts, priceIn, type Price, type Product } from "../api/catalog";
import { placeOrder } from "../api/fulfillment";
import { ApiError } from "../api/client";
import { useCart } from "../shop/cart";
import { useStore } from "../shop/store";
import { StorePicker } from "../shop/StorePicker";
import { recentOrders, rememberOrder } from "../shop/recentOrders";
import { formatCents } from "../util/money";

export function ShopPage() {
  const navigate = useNavigate();
  const cart = useCart();
  const [store, setStore] = useStore();
  const [checkout, setCheckout] = useState<{ busy: boolean; error?: string; orderId?: string }>({ busy: false });

  const products = useQuery({ queryKey: ["products"], queryFn: listProducts });
  // One price call per product, in parallel (a handful of demo products; a real shop would use a batch call).
  const prices = useQueries({
    queries: (products.data ?? []).map((p) => ({
      queryKey: ["price", store.id, p.id],
      queryFn: () => priceIn(store.id, p.id),
      refetchInterval: 30_000, // markdowns change prices during the day
    })),
  });

  const forSale: { product: Product; price: Price }[] = (products.data ?? []).flatMap((product, i) => {
    const price = prices[i]?.data;
    return price ? [{ product, price }] : []; // not sold in this store: not shown
  });
  const loadingPrices = prices.some((q) => q.isPending);

  async function placeTheOrder() {
    // Same id on a retry: fulfillment recognises it, so a double tap never makes two orders.
    const orderId = checkout.orderId ?? crypto.randomUUID();
    setCheckout({ busy: true, orderId });
    try {
      const order = await placeOrder({
        orderId,
        storeId: store.id,
        lines: cart.lines.map((l) => ({ productId: l.productId, quantity: l.quantity })),
      });
      rememberOrder(order.id);
      cart.clear();
      navigate(`/shop/orders/${order.id}`);
    } catch (e) {
      const message = e instanceof ApiError ? e.message : "Could not place the order. Try again.";
      // a refused order (out of stock, not sold) gets a new id next time; a lost answer keeps it
      setCheckout({ busy: false, error: message, orderId: e instanceof ApiError ? undefined : orderId });
    }
  }

  return (
    <div className="shop">
      <section>
        <div className="page-head">
          <h1>Groceries from {store.name}</h1>
          <StorePicker store={store} onChange={(id) => {
            // prices and stock differ per store: start a new cart (and a new order id)
            if (id !== store.id) { cart.clear(); setCheckout({ busy: false }); }
            setStore(id);
          }} />
        </div>
        {products.isPending || loadingPrices ? <p className="muted">Loading products…</p> : null}
        {products.isError ? <p className="error">Could not load the products.</p> : null}
        <div className="grid">
          {forSale.map(({ product, price }) => (
            <article key={product.id} className="card product">
              <p className="muted small">{product.category}</p>
              <h2>{product.name}</h2>
              <p className="price">
                <strong>{formatCents(price.priceCents)}</strong>
                {price.priceCents < price.basePriceCents && (
                  <s className="muted"> {formatCents(price.wasPriceCents ?? price.basePriceCents)}</s>
                )}
              </p>
              {price.source !== "BASE" && <p className="badge">{price.label}</p>}
              <div className="stepper">
                <button aria-label={`One less ${product.name}`} onClick={() => cart.remove(product.id)}
                        disabled={cart.quantityOf(product.id) === 0}>−</button>
                <span aria-label={`${product.name} in cart`}>{cart.quantityOf(product.id)}</span>
                <button aria-label={`Add ${product.name}`} onClick={() => cart.add(product.id, product.name, price.priceCents)}>+</button>
              </div>
            </article>
          ))}
        </div>
      </section>

      <aside className="card cart" aria-label="Cart">
        <h2>Cart</h2>
        {cart.lines.length === 0 ? (
          <p className="muted">Your cart is empty.</p>
        ) : (
          <ul className="lines">
            {cart.lines.map((l) => (
              <li key={l.productId}>
                <span>{l.quantity} × {l.name}</span>
                <span>{formatCents(l.unitPriceCents * l.quantity)}</span>
              </li>
            ))}
          </ul>
        )}
        <p className="total"><span>Total</span><strong>{formatCents(cart.total)}</strong></p>
        <button className="primary wide" disabled={cart.count === 0 || checkout.busy} onClick={() => void placeTheOrder()}>
          {checkout.busy ? "Placing order…" : "Place order"}
        </button>
        {checkout.error && <p className="error small" role="alert">{checkout.error}</p>}
        <p className="muted small">The store confirms the price when you order.</p>

        {recentOrders().length > 0 && (
          <>
            <h3>Your recent orders</h3>
            <ul className="links">
              {recentOrders().map((id) => (
                <li key={id}><Link to={`/shop/orders/${id}`}>{id.slice(0, 8)}…</Link></li>
              ))}
            </ul>
          </>
        )}
      </aside>
    </div>
  );
}
