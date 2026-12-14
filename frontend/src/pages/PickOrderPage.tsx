import { Link, useParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  cancelOrder, finishPicking, getOrder, handOver, markShort, packOrder, pickItems, pickList, startPicking,
  type Order, type OrderLine, type PickTask,
} from "../api/fulfillment";
import { assignmentForOrder, type Assignment } from "../api/couriers";
import { ApiError } from "../api/client";
import { useAuth } from "../auth/auth";
import { actionError, itemCount, itemsLabel, shortId } from "../picker/picking";
import { minutesUntil } from "../util/time";

/**
 * One order on the shop floor, from "start" to "bag in the courier's hands".
 * The screen only shows the next allowed action; the server enforces the same rules
 * (right picker, no over-pick, every line done before packing) and answers 409/403 otherwise.
 */
export function PickOrderPage() {
  const { orderId = "" } = useParams();
  const { user } = useAuth();
  const queryClient = useQueryClient();

  const order = useQuery({
    queryKey: ["pick-order", orderId],
    queryFn: () => getOrder(orderId),
    // a packed bag waits for the courier: watch for changes made elsewhere (courier app, other picker)
    refetchInterval: (q) => (q.state.data?.status === "PACKED" ? 3_000 : false),
  });
  const o = order.data;
  const mine = o?.status === "PICKING" && o.pickerId === user?.subject;

  const tasks = useQuery({
    queryKey: ["pick-list", orderId],
    queryFn: () => pickList(orderId),
    enabled: mine,
    placeholderData: (previous) => previous, // no flicker between picks
  });

  const assignment = useQuery({
    queryKey: ["assignment", orderId],
    queryFn: () => assignmentForOrder(orderId),
    enabled: o?.status === "PACKED",
    refetchInterval: 3_000,
  });

  const saved = (next: Order) => {
    queryClient.setQueryData(["pick-order", orderId], next);
    queryClient.invalidateQueries({ queryKey: ["pick-list", orderId] });
    queryClient.invalidateQueries({ queryKey: ["queue"] });
  };

  // Every action answers with the new order. On 409 the floor moved on without us: reload.
  const act = useMutation({
    mutationFn: (action: () => Promise<Order>) => action(),
    onSuccess: saved,
    onError: (e) => {
      if (e instanceof ApiError && (e.status === 409 || e.status === 403)) {
        queryClient.invalidateQueries({ queryKey: ["pick-order", orderId] });
        queryClient.invalidateQueries({ queryKey: ["pick-list", orderId] });
      }
    },
  });
  // Packing has its own mutation: a 409 here means inventory could not take the stock out
  // (the hold ran out and the items were sold meanwhile), and the picker needs a way out.
  const pack = useMutation({
    mutationFn: () => packOrder(orderId),
    onSuccess: saved,
    onError: () => queryClient.invalidateQueries({ queryKey: ["pick-order", orderId] }), // someone may have packed it
  });
  const stockGone = pack.error instanceof ApiError && pack.error.status === 409;

  // Also busy while the pick list reloads after a pick: until then the screen still shows the
  // item just picked, and a second tap on it would pick it twice (refused as an over-pick).
  const busy = act.isPending || pack.isPending || tasks.isFetching;
  const run = (action: () => Promise<Order>) => () => act.mutate(action);

  if (order.isError) {
    const notFound = order.error instanceof ApiError && order.error.status === 404;
    return (
      <section className="card">
        <h2>{notFound ? "Order not found" : "Could not load the order"}</h2>
        <Link to="/picker">Back to the queue</Link>
      </section>
    );
  }
  if (!o) return <p className="muted">Loading…</p>;

  return (
    <div className="picker">
      <p><Link to="/picker">← Queue</Link></p>
      <h1>Order {shortId(o.id)}</h1>
      <p className="muted">{itemsLabel(o)} · <span className="badge">{o.status.toLowerCase().replace("_", " ")}</span></p>

      {act.isError && <p className="error" role="alert">{actionError(act.error)}</p>}

      {o.status === "PLACED" && (
        <section className="card">
          <LineList lines={o.lines} />
          <button className="primary big" onClick={run(() => startPicking(o.id))} disabled={busy}>Start picking</button>
        </section>
      )}

      {o.status === "PICKING" && !mine && (
        <section className="card"><p>Another picker is working on this order.</p></section>
      )}

      {mine && (
        <Picking order={o} tasks={tasks.data} busy={busy}
          onPick={(t, qty) => run(() => pickItems(o.id, t.productId, qty))()}
          onShort={(t) => run(() => markShort(o.id, t.productId))()}
          onFinish={run(() => finishPicking(o.id))} />
      )}

      {o.status === "PICKED" && !stockGone && (
        <section className="card">
          <h2>Pack the bag</h2>
          <LineList lines={o.lines} />
          <button className="primary big" onClick={() => pack.mutate()} disabled={busy}>Bag is packed</button>
          {pack.isError && <p className="error small" role="alert">{actionError(pack.error)}</p>}
        </section>
      )}

      {o.status === "PICKED" && stockGone && (
        <section className="card" aria-label="Stock is gone">
          <h2>The stock for this order is gone</h2>
          <p>
            The order waited too long, so its hold on the stock ran out, and another order has
            bought the items meanwhile. Put the items back on the shelf and cancel the order.
          </p>
          <div className="actions">
            <button className="primary big" disabled={busy}
              onClick={run(() => cancelOrder(o.id, "out of stock at packing: the hold ran out"))}>
              Cancel order
            </button>
            <button onClick={() => pack.mutate()} disabled={busy}>Try packing again</button>
          </div>
        </section>
      )}

      {o.status === "PACKED" && (
        <section className="card">
          <h2>Waiting for the courier</h2>
          <CourierStatus assignment={assignment.data} />
          {assignment.data?.status === "AT_PICKUP" && assignment.data.courierId && (
            <button className="primary big" disabled={busy}
              onClick={run(() => handOver(o.id, assignment.data!.courierId!))}>
              Hand over the bag
            </button>
          )}
        </section>
      )}

      {o.status === "HANDED_OVER" && (
        <section className="card">
          <h2>Done</h2>
          <p>The bag is with the courier.</p>
          <Link className="button primary big" to="/picker">Back to the queue</Link>
        </section>
      )}

      {o.status === "CANCELLED" && (
        <section className="card">
          <h2>Cancelled</h2>
          <p>{o.cancelReason ?? "The order was cancelled."} Put any picked items back.</p>
          <Link to="/picker">Back to the queue</Link>
        </section>
      )}
    </div>
  );
}

type PickingProps = {
  order: Order;
  tasks?: PickTask[];
  busy: boolean;
  onPick: (t: PickTask, quantity: number) => void;
  onShort: (t: PickTask) => void;
  onFinish: () => void;
};

/** The walk: the next shelf first and big, the rest of the route below, finished lines at the end. */
function Picking({ order, tasks, busy, onPick, onShort, onFinish }: PickingProps) {
  const byId = new Map(order.lines.map((l) => [l.productId, l]));
  const total = itemCount(order);
  const done = order.lines.reduce((n, l) => n + (l.short ? l.ordered : l.picked), 0);
  const closed = order.lines.filter((l) => l.short || l.picked === l.ordered);

  if (!tasks) return <p className="muted">Loading the pick list…</p>;
  const [next, ...later] = tasks;

  return (
    <>
      <section className="card">
        <progress max={total} value={done} aria-label="Picked" />
        <p className="muted small">{done} of {total} items done</p>

        {next ? (
          <div className="next-task" aria-label="Next item">
            <p className="location">{next.location}</p>
            <p><strong>{byId.get(next.productId)?.name ?? next.productId}</strong> · take {next.quantity}</p>
            <div className="actions">
              <button className="primary big" onClick={() => onPick(next, next.quantity)} disabled={busy}>
                Picked {next.quantity}
              </button>
              {next.quantity > 1 && (
                <button onClick={() => onPick(next, 1)} disabled={busy}>Picked 1</button>
              )}
              <button onClick={() => onShort(next)} disabled={busy}>Not on the shelf</button>
            </div>
          </div>
        ) : (
          <>
            <p>Everything is picked.</p>
            <button className="primary big" onClick={onFinish} disabled={busy}>Finish picking</button>
          </>
        )}
      </section>

      {later.length > 0 && (
        <section className="card">
          <h2>Then</h2>
          <ol className="route">
            {later.map((t) => (
              <li key={t.productId}>
                <span className="location small">{t.location}</span>
                <span>{byId.get(t.productId)?.name ?? t.productId}</span>
                <span className="muted">× {t.quantity}</span>
              </li>
            ))}
          </ol>
        </section>
      )}

      {closed.length > 0 && (
        <section className="card">
          <h2>In the bag</h2>
          <LineList lines={closed} />
        </section>
      )}
    </>
  );
}

function LineList({ lines }: { lines: OrderLine[] }) {
  return (
    <ul className="lines">
      {lines.map((l) => (
        <li key={l.productId}>
          <span>
            {l.picked > 0 || l.short ? `${l.picked} of ${l.ordered}` : l.ordered} × {l.name}
            {l.short && <span className="badge warn">short</span>}
          </span>
          <span className="muted">{l.location}</span>
        </li>
      ))}
    </ul>
  );
}

function CourierStatus({ assignment }: { assignment?: Assignment | null }) {
  if (!assignment) return <p>Asking for a courier…</p>;
  if (assignment.status === "WAITING") {
    return <p>No free courier near the store yet. Dispatch keeps trying; the bag can wait here.</p>;
  }
  switch (assignment.status) {
    case "OFFERED": return <p>Offered to a courier nearby, waiting for their answer…</p>;
    case "ASSIGNED": {
      const eta = assignment.assignedAt && assignment.etaSeconds
        ? minutesUntil(assignment.assignedAt, assignment.etaSeconds) : undefined;
      return <p>A courier is on the way{eta !== undefined ? `, about ${eta} min` : ""}.</p>;
    }
    case "AT_PICKUP": return <p><strong>The courier is at the door.</strong></p>;
    case "PICKED_UP": return <p>The courier has the bag.</p>;
    default: return <p className="muted">Courier job: {assignment.status.toLowerCase()}</p>;
  }
}
