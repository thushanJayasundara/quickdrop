import { useParams, Link } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { cancelOrder, getOrder } from "../api/fulfillment";
import { ApiError } from "../api/client";
import { useOrderTracking } from "../tracking/useOrderTracking";
import { TrackingTimeline } from "../tracking/TrackingTimeline";
import { formatCents } from "../util/money";

/** One order: what was bought (fulfillment) and where it is right now (live, notification-service). */
export function OrderPage() {
  const { orderId } = useParams();
  const queryClient = useQueryClient();
  const tracking = useOrderTracking(orderId);
  const stage = tracking.update?.stage;

  const order = useQuery({
    // the stage in the key: when tracking moves on, reload the lines (picked, short, charged)
    queryKey: ["order", orderId, stage],
    queryFn: () => getOrder(orderId!),
    enabled: !!orderId,
    placeholderData: (previous) => previous,
  });

  const cancel = useMutation({
    mutationFn: () => cancelOrder(orderId!, "cancelled by the customer"),
    onSuccess: (o) => queryClient.setQueryData(["order", orderId, stage], o),
  });

  if (order.isError) {
    const notFound = order.error instanceof ApiError && order.error.status === 404;
    return (
      <section className="card">
        <h2>{notFound ? "Order not found" : "Could not load the order"}</h2>
        <Link to="/shop">Back to the shop</Link>
      </section>
    );
  }
  const o = order.data;

  return (
    <div className="order">
      <p><Link to="/shop">← Shop</Link></p>
      <h1>Order {orderId?.slice(0, 8)}</h1>

      <section className="card">
        <TrackingTimeline tracking={tracking} />
      </section>

      {o && (
        <section className="card">
          <h2>What you ordered</h2>
          <ul className="lines">
            {o.lines.map((l) => (
              <li key={l.productId}>
                <span>
                  {l.ordered} × {l.name}
                  {l.short && <span className="badge warn"> only {l.picked} in stock</span>}
                </span>
                <span>{formatCents(l.unitPriceCents * l.ordered)}</span>
              </li>
            ))}
          </ul>
          <p className="total"><span>Subtotal</span><strong>{formatCents(o.subtotalCents)}</strong></p>
          {o.chargedCents > 0 && o.chargedCents !== o.subtotalCents && (
            <p className="total"><span>Charged (only what was picked)</span><strong>{formatCents(o.chargedCents)}</strong></p>
          )}
          {o.status === "PLACED" && (
            <button onClick={() => cancel.mutate()} disabled={cancel.isPending}>Cancel order</button>
          )}
          {cancel.isError && <p className="error small">{(cancel.error as Error).message}</p>}
        </section>
      )}
    </div>
  );
}
