import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  acceptOrder, handOverOrder, kitchenOrders, markReady, myVenues, rejectOrder, setItemAvailable, setVenueOpen, venueMenu,
  type RestaurantOrder,
} from "../api/restaurants";
import { formatMinutes, minutesSince, minutesUntil } from "../util/time";
import { shortId } from "../picker/picking";

/**
 * The restaurant's kitchen screen: open or close, three columns (new, preparing, ready),
 * and a sold-out switch per dish. Polls order-service every few seconds; a courier's arrival
 * comes in through courier.dispatch and unlocks "Hand over".
 */
export function KitchenPage() {
  const venues = useQuery({ queryKey: ["venues", "mine"], queryFn: myVenues });
  const [chosen, setChosen] = useState<string>();
  const venueId = chosen ?? venues.data?.[0]?.id;

  if (venues.isError) return <p className="error">Could not load your restaurants.</p>;
  if (!venues.data) return <p className="muted">Loading…</p>;
  if (venues.data.length === 0) {
    return <section className="card"><h2>No restaurant yet</h2><p className="muted">Ask an admin to invite your email to a restaurant.</p></section>;
  }

  return (
    <div className="kitchen">
      <h1>Kitchen</h1>
      {venues.data.length > 1 && (
        <label className="small muted">Restaurant{" "}
          <select value={venueId} onChange={(e) => setChosen(e.target.value)}>
            {venues.data.map((v) => <option key={v.id} value={v.id}>{v.name}</option>)}
          </select>
        </label>
      )}
      {venueId && <Kitchen key={venueId} venueId={venueId} />}
    </div>
  );
}

function Kitchen({ venueId }: { venueId: string }) {
  const queryClient = useQueryClient();
  const menu = useQuery({ queryKey: ["venue", venueId], queryFn: () => venueMenu(venueId) });
  const orders = useQuery({ queryKey: ["kitchen", venueId], queryFn: () => kitchenOrders(venueId), refetchInterval: 3_000 });
  const refresh = () => {
    void queryClient.invalidateQueries({ queryKey: ["kitchen", venueId] });
    void queryClient.invalidateQueries({ queryKey: ["venue", venueId] });
  };
  const toggleOpen = useMutation({ mutationFn: (open: boolean) => setVenueOpen(venueId, open), onSettled: refresh });
  const toggleItem = useMutation({
    mutationFn: ({ id, available }: { id: string; available: boolean }) => setItemAvailable(venueId, id, available),
    onSettled: refresh,
  });

  const venue = menu.data?.venue;
  const list = orders.data ?? [];
  const column = (s: RestaurantOrder["status"]) => list.filter((o) => o.status === s);

  return (
    <>
      {venue && (
        <section className="card venue-bar">
          <strong>{venue.name}</strong>
          <span className={`badge${venue.open ? "" : " warn"}`}>{venue.open ? "open" : "closed"}</span>
          <button className={venue.open ? "" : "primary"} disabled={toggleOpen.isPending} onClick={() => toggleOpen.mutate(!venue.open)}>
            {venue.open ? "Close for orders" : "Open for orders"}
          </button>
        </section>
      )}
      {orders.isError && <p className="error">Could not load the orders.</p>}

      <div className="kitchen-columns">
        <Column title="New" orders={column("PLACED")} onDone={refresh} />
        <Column title="Preparing" orders={column("ACCEPTED")} onDone={refresh} />
        <Column title="Ready" orders={column("READY")} onDone={refresh} />
      </div>

      {menu.data && (
        <section className="card">
          <h2>Menu</h2>
          <ul className="lines">
            {menu.data.items.map((i) => (
              <li key={i.id}>
                <span>{i.name}{!i.available && <span className="badge warn">sold out</span>}</span>
                <button disabled={toggleItem.isPending} onClick={() => toggleItem.mutate({ id: i.id, available: !i.available })}>
                  {i.available ? `Sold out: ${i.name}` : `Back on: ${i.name}`}
                </button>
              </li>
            ))}
          </ul>
        </section>
      )}
    </>
  );

}

// Top level on purpose: a component made inside render would remount on every poll and lose a half-typed reason.
function Column({ title, orders, onDone }: { title: string; orders: RestaurantOrder[]; onDone: () => void }) {
  return (
    <section className="card" aria-label={title}>
      <h2>{title} <span className="muted small">{orders.length}</span></h2>
      {orders.length === 0 && <p className="muted small">Nothing here.</p>}
      {orders.map((o) => <Ticket key={o.id} order={o} onDone={onDone} />)}
    </section>
  );
}

function Ticket({ order: o, onDone }: { order: RestaurantOrder; onDone: () => void }) {
  const [rejecting, setRejecting] = useState(false);
  const [reason, setReason] = useState("");
  const act = useMutation({
    mutationFn: (step: "accept" | "ready" | "hand-over" | "reject") =>
      step === "accept" ? acceptOrder(o.id)
        : step === "ready" ? markReady(o.id)
          : step === "hand-over" ? handOverOrder(o.id)
            : rejectOrder(o.id, reason.trim()),
    onSettled: onDone,
  });
  const busy = act.isPending;
  const courierHere = o.courier?.status === "AT_PICKUP";
  const left = o.readyBy ? minutesUntil(o.readyBy) : undefined;

  return (
    <article className="ticket" aria-label={`Order ${shortId(o.id)}`}>
      <header>
        <strong>#{shortId(o.id)}</strong>
        <span className="muted small">{formatMinutes(minutesSince(o.createdAt))} ago</span>
      </header>
      <ul>
        {o.lines.map((l) => <li key={l.menuItemId}>{l.quantity} × {l.name}</li>)}
      </ul>

      {o.status === "ACCEPTED" && left !== undefined && (
        <p className={`small${left < 0 ? " error" : " muted"}`}>{left >= 0 ? `Ready in ${left} min` : `${-left} min late`}</p>
      )}
      {o.status !== "PLACED" && (
        <p className="small muted">
          {!o.courier ? "Looking for a courier…" : courierHere ? "Courier at the door" : `Courier on the way${o.courier.etaSeconds ? ` (${Math.max(1, Math.round(o.courier.etaSeconds / 60))} min)` : ""}`}
        </p>
      )}

      {o.status === "PLACED" && !rejecting && (
        <div className="actions">
          <button className="primary" disabled={busy} onClick={() => act.mutate("accept")}>Accept</button>
          <button disabled={busy} onClick={() => setRejecting(true)}>Reject</button>
        </div>
      )}
      {o.status === "PLACED" && rejecting && (
        <form className="actions" onSubmit={(e) => { e.preventDefault(); act.mutate("reject"); }}>
          <input aria-label="Reason" placeholder="Why? (e.g. out of buns)" value={reason} onChange={(e) => setReason(e.target.value)} />
          <button type="submit" disabled={busy || reason.trim() === ""}>Reject order</button>
          <button type="button" onClick={() => setRejecting(false)}>Back</button>
        </form>
      )}
      {o.status === "ACCEPTED" && (
        <div className="actions"><button className="primary" disabled={busy} onClick={() => act.mutate("ready")}>Food is ready</button></div>
      )}
      {o.status === "READY" && (
        <div className="actions">
          <button className="primary" disabled={busy || !courierHere} onClick={() => act.mutate("hand-over")}
            title={courierHere ? undefined : "Waiting for the courier"}>Hand over</button>
        </div>
      )}
      {act.isError && <p className="error small" role="alert">{(act.error as Error).message}</p>}
    </article>
  );
}
