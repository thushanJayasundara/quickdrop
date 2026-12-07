import { Link, useNavigate } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { startPicking, storeQueue, type Order } from "../api/fulfillment";
import { useAuth } from "../auth/auth";
import { useStore } from "../shop/store";
import { StorePicker } from "../shop/StorePicker";
import { formatMinutes, minutesSince } from "../util/time";
import { actionError, itemsLabel, LATE_AFTER_MINUTES, shortId } from "../picker/picking";

const REFRESH_MS = 5_000;

/**
 * The picker's home: what to pick next, and which bags wait at the door for a courier.
 * Polls every few seconds; the server decides the order (oldest first).
 */
export function PickerPage() {
  const { user } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [store, setStore] = useStore();

  const toPick = useQuery({
    queryKey: ["queue", store.id, "to-pick"],
    queryFn: () => storeQueue(store.id),
    refetchInterval: REFRESH_MS,
  });
  const atDoor = useQuery({
    queryKey: ["queue", store.id, "at-door"],
    queryFn: () => storeQueue(store.id, ["PICKED", "PACKED"]),
    refetchInterval: REFRESH_MS,
  });

  const mine = toPick.data?.find((o) => o.status === "PICKING" && o.pickerId === user?.subject);
  const next = toPick.data?.find((o) => o.status === "PLACED");

  // Two pickers can tap at the same moment: the server lets one win, the other gets 409.
  const take = useMutation({
    mutationFn: (id: string) => startPicking(id),
    onSuccess: (o) => navigate(`/picker/orders/${o.id}`),
    onError: () => queryClient.invalidateQueries({ queryKey: ["queue", store.id] }),
  });

  return (
    <div className="picker">
      <div className="page-head">
        <h1>Picking at {store.name}</h1>
        <StorePicker store={store} onChange={setStore} />
      </div>

      <section className="card">
        {mine ? (
          <>
            <p>You are picking order <strong>{short(mine.id)}</strong>.</p>
            <Link className="button primary big" to={`/picker/orders/${mine.id}`}>Continue picking</Link>
          </>
        ) : next ? (
          <>
            <p>Oldest waiting order: <strong>{short(next.id)}</strong> · {itemsLabel(next)} · {age(next)}</p>
            <button className="primary big" onClick={() => take.mutate(next.id)} disabled={take.isPending}>
              Pick next order
            </button>
          </>
        ) : (
          <p className="muted">{toPick.isLoading ? "Loading…" : "Nothing to pick right now."}</p>
        )}
        {take.isError && <p className="error small">{actionError(take.error)}</p>}
      </section>

      <section className="card">
        <h2>To pick ({toPick.data?.length ?? 0})</h2>
        <OrderList orders={toPick.data} me={user?.subject} />
        {toPick.isError && <p className="error small">Could not load the queue. Retrying…</p>}
      </section>

      <section className="card">
        <h2>Waiting for a courier ({atDoor.data?.length ?? 0})</h2>
        <OrderList orders={atDoor.data} me={user?.subject} />
      </section>
    </div>
  );
}

function OrderList({ orders, me }: { orders?: Order[]; me?: string }) {
  if (!orders?.length) return <p className="muted small">None.</p>;
  return (
    <ul className="queue">
      {orders.map((o) => (
        <li key={o.id}>
          <Link to={`/picker/orders/${o.id}`}>
            <strong>{short(o.id)}</strong>
            <span className="muted">{itemsLabel(o)} · {age(o)}</span>
            <span>
              {minutesSince(o.createdAt) >= LATE_AFTER_MINUTES && <span className="badge warn">late</span>}
              <span className="badge">{label(o, me)}</span>
            </span>
          </Link>
        </li>
      ))}
    </ul>
  );
}

function label(o: Order, me?: string): string {
  switch (o.status) {
    case "PLACED": return "waiting";
    case "PICKING": return o.pickerId === me ? "you are picking" : "being picked";
    case "PICKED": return "to pack";
    case "PACKED": return "packed";
    default: return o.status.toLowerCase();
  }
}

const short = shortId;
const age = (o: Order) => `${formatMinutes(minutesSince(o.createdAt))} ago`;
