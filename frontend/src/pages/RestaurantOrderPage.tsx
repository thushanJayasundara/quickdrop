import { Link, useParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { cancelRestaurantOrder, getRestaurantOrder } from "../api/restaurants";
import { ApiError } from "../api/client";
import { describe, isFinished, STEPS } from "../restaurants/progress";
import { formatCents } from "../util/money";

/**
 * A restaurant order, refreshed every few seconds until it is delivered or cancelled.
 * (Grocery orders are pushed over a WebSocket by notification-service; restaurant orders poll
 * order-service, which already knows every courier step from courier.dispatch.)
 */
export function RestaurantOrderPage() {
  const { orderId = "" } = useParams();
  const queryClient = useQueryClient();
  const order = useQuery({
    queryKey: ["restaurant-order", orderId],
    queryFn: () => getRestaurantOrder(orderId),
    refetchInterval: (q) => (q.state.data && isFinished(q.state.data) ? false : 3_000),
  });
  const cancel = useMutation({
    mutationFn: () => cancelRestaurantOrder(orderId, "changed my mind"),
    onSuccess: (o) => queryClient.setQueryData(["restaurant-order", orderId], o),
  });

  if (order.isError) {
    const notFound = order.error instanceof ApiError && order.error.status === 404;
    return <section className="card"><h2>{notFound ? "Order not found" : "Could not load the order"}</h2><Link to="/restaurants">Restaurants</Link></section>;
  }
  const o = order.data;
  if (!o) return <p className="muted">Loading…</p>;
  const { step, text } = describe(o);
  const current = STEPS.findIndex((s) => s.key === step);

  return (
    <div className="order">
      <p><Link to="/restaurants">← Restaurants</Link></p>
      <h1>{o.venue.name}</h1>
      <section className="card">
        {o.status === "CANCELLED" ? (
          <ol className="steps" aria-label="Order progress"><li className="step cancelled" aria-current="step">Cancelled</li></ol>
        ) : (
          <ol className="steps" aria-label="Order progress">
            {STEPS.map((s, i) => (
              <li key={s.key} className={`step${i < current ? " done" : ""}${i === current ? " now" : ""}`} aria-current={i === current ? "step" : undefined}>{s.label}</li>
            ))}
          </ol>
        )}
        <p className="tracking-text">{text}</p>
      </section>

      <section className="card">
        <h2>What you ordered</h2>
        <ul className="lines">
          {o.lines.map((l) => <li key={l.menuItemId}><span>{l.quantity} × {l.name}</span><span>{formatCents(l.lineTotalCents)}</span></li>)}
        </ul>
        <p className="total small"><span>Delivery to {o.delivery.address} ({(o.distanceMeters / 1000).toFixed(1)} km)</span><span>{formatCents(o.deliveryFeeCents)}</span></p>
        <p className="total"><span>Total</span><strong>{formatCents(o.totalCents)}</strong></p>
        {o.status === "PLACED" && <button onClick={() => cancel.mutate()} disabled={cancel.isPending}>Cancel order</button>}
        {cancel.isError && <p className="error small">{(cancel.error as Error).message}</p>}
      </section>
    </div>
  );
}
