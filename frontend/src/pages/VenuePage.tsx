import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import { useQuery } from "@tanstack/react-query";
import { placeRestaurantOrder, quoteBasket, venueMenu, type Basket, type MenuItem } from "../api/restaurants";
import { ApiError } from "../api/client";
import { useCart } from "../shop/cart";
import { DEMO_ADDRESSES, nearestAddressIndex } from "../restaurants/addresses";
import { formatCents } from "../util/money";

/**
 * One restaurant's menu, a cart and the checkout. The total shown is the SERVER's price preview
 * (order-service asks venue-service for current prices and adds the delivery fee by distance),
 * so the customer pays exactly what they saw.
 */
export function VenuePage() {
  const { venueId = "" } = useParams();
  const navigate = useNavigate();
  const cart = useCart();
  const [chosenAddress, setAddressIndex] = useState<number>(); // until chosen: the nearest one
  const [checkout, setCheckout] = useState<{ busy: boolean; error?: string; orderId?: string }>({ busy: false });

  const menu = useQuery({ queryKey: ["venue", venueId], queryFn: () => venueMenu(venueId), refetchInterval: 30_000 });
  const venue = menu.data?.venue;
  const addressIndex = chosenAddress ?? (venue ? nearestAddressIndex(venue) : 0);
  const delivery = DEMO_ADDRESSES[addressIndex];
  const basket: Basket = {
    venueId,
    items: cart.lines.map((l) => ({ menuItemId: l.productId, quantity: l.quantity })),
    delivery,
  };

  const quote = useQuery({
    queryKey: ["quote", basket],
    queryFn: () => quoteBasket(basket),
    enabled: cart.count > 0 && !!venue?.open,
    placeholderData: (previous) => previous,
  });

  async function order() {
    // Same id on a retry: order-service recognises it, so a double tap never makes two orders.
    const orderId = checkout.orderId ?? crypto.randomUUID();
    setCheckout({ busy: true, orderId });
    try {
      const placed = await placeRestaurantOrder(orderId, basket);
      cart.clear();
      navigate(`/restaurants/orders/${placed.id}`);
    } catch (e) {
      // refused (closed, sold out, too far): a new id next time; a lost answer keeps the id
      setCheckout({ busy: false, error: e instanceof ApiError ? e.message : "Could not place the order. Try again.", orderId: e instanceof ApiError ? undefined : orderId });
    }
  }

  if (menu.isError) {
    return <section className="card"><h2>Restaurant not found</h2><Link to="/restaurants">All restaurants</Link></section>;
  }
  if (!venue) return <p className="muted">Loading the menu…</p>;

  const byCategory = groupBy(menu.data!.items, (i) => i.category);

  return (
    <div className="shop">
      <section>
        <p><Link to="/restaurants">← Restaurants</Link></p>
        <h1>{venue.name}</h1>
        <p className="muted">{venue.cuisine} · {venue.address} · ready in about {venue.prepMinutes} min</p>
        {!venue.open && <p className="error">Closed right now: you can look at the menu, but not order.</p>}

        {[...byCategory].map(([category, items]) => (
          <section key={category} className="menu-section">
            <h2>{category}</h2>
            <ul className="menu">
              {items.map((item) => <Dish key={item.id} item={item} canOrder={venue.open} cart={cart} />)}
            </ul>
          </section>
        ))}
      </section>

      <aside className="card cart" aria-label="Cart">
        <h2>Your order</h2>
        {cart.count === 0 ? <p className="muted">Add something from the menu.</p> : (
          <>
            <ul className="lines">
              {cart.lines.map((l) => (
                <li key={l.productId}><span>{l.quantity} × {l.name}</span><span>{formatCents(l.unitPriceCents * l.quantity)}</span></li>
              ))}
            </ul>
            <label className="small muted" htmlFor="address">Deliver to</label>
            <select id="address" value={addressIndex} onChange={(e) => setAddressIndex(Number(e.target.value))}>
              {DEMO_ADDRESSES.map((a, i) => <option key={a.address} value={i}>{a.address}</option>)}
            </select>
            {quote.data && (
              <>
                <p className="total small"><span>Delivery ({(quote.data.distanceMeters / 1000).toFixed(1)} km)</span><span>{formatCents(quote.data.deliveryFeeCents)}</span></p>
                <p className="total"><span>Total</span><strong>{formatCents(quote.data.totalCents)}</strong></p>
              </>
            )}
            {quote.isError && <p className="error small">{(quote.error as Error).message}</p>}
            <button className="primary wide" disabled={checkout.busy || !quote.data || quote.isFetching} onClick={() => void order()}>
              Order
            </button>
            {checkout.error && <p className="error small" role="alert">{checkout.error}</p>}
          </>
        )}
      </aside>
    </div>
  );
}

function Dish({ item, canOrder, cart }: { item: MenuItem; canOrder: boolean; cart: ReturnType<typeof useCart> }) {
  const n = cart.quantityOf(item.id);
  return (
    <li className={item.available ? "" : "sold-out"}>
      <div>
        <strong>{item.name}</strong>
        {item.description && <p className="muted small">{item.description}</p>}
      </div>
      <span className="price">{formatCents(item.priceCents)}</span>
      {!item.available ? <span className="badge warn">sold out</span> : (
        <span className="stepper">
          {n > 0 && <button aria-label={`One less ${item.name}`} onClick={() => cart.remove(item.id)}>−</button>}
          {n > 0 && <span aria-label={`${item.name} in cart`}>{n}</span>}
          <button aria-label={`Add ${item.name}`} disabled={!canOrder} onClick={() => cart.add(item.id, item.name, item.priceCents)}>+</button>
        </span>
      )}
    </li>
  );
}

function groupBy<T>(items: T[], key: (t: T) => string): Map<string, T[]> {
  const out = new Map<string, T[]>();
  for (const i of items) out.set(key(i), [...(out.get(key(i)) ?? []), i]);
  return out;
}
