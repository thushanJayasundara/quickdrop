import { lazy, Suspense } from "react";
import { Link } from "react-router";
import { useMutation, useQueries, useQuery, useQueryClient } from "@tanstack/react-query";
import { listProducts, priceIn } from "../api/catalog";
import { courierMap, courierStats } from "../api/couriers";
import { storeQueue, type Order } from "../api/fulfillment";
import { expiringLots, stockLevels } from "../api/inventory";
import { approvePurchaseOrder, cancelPurchaseOrder, purchaseOrders, type PurchaseOrder } from "../api/replenishment";
import { useAuth } from "../auth/auth";
import { useStore } from "../shop/store";
import { StorePicker } from "../shop/StorePicker";
import { buildStockRows, FLAG_TEXT, type StockRow } from "../ops/stockRows";
import { itemsLabel, LATE_AFTER_MINUTES, shortId } from "../picker/picking";
import { formatCents } from "../util/money";
import { formatMinutes, minutesSince } from "../util/time";

// Leaflet touches `window` at import time and is the biggest dependency: load it only here.
const CourierMap = lazy(() => import("../ops/CourierMap").then((m) => ({ default: m.CourierMap })));

const MAP_RADIUS = 5000;
const EXPIRY_DAYS = 3;

/**
 * One store at a glance, for the shift lead: orders, couriers on a live map, stock that needs
 * attention (sold out, low, expiring) and the reorders the forecast suggests. Every number comes
 * from the service that owns it; the page only joins them. Each section polls on its own clock,
 * so a slow or failing service greys out its own section, never the whole page.
 */
export function OpsPage() {
  const { hasRole } = useAuth();
  const isBuyer = hasRole("ADMIN");
  const queryClient = useQueryClient();
  const [STORE, setStore] = useStore();

  const toPick = useQuery({ queryKey: ["queue", STORE.id, "to-pick"], queryFn: () => storeQueue(STORE.id), refetchInterval: 5_000 });
  const atDoor = useQuery({
    queryKey: ["queue", STORE.id, "at-door"], queryFn: () => storeQueue(STORE.id, ["PICKED", "PACKED"]), refetchInterval: 5_000,
  });
  const stats = useQuery({ queryKey: ["courier-stats"], queryFn: courierStats, refetchInterval: 5_000 });
  const couriers = useQuery({
    queryKey: ["courier-map", STORE.id], queryFn: () => courierMap(STORE.lat, STORE.lng, MAP_RADIUS), refetchInterval: 3_000,
  });

  const products = useQuery({ queryKey: ["products"], queryFn: listProducts, staleTime: 5 * 60_000 });
  const ids = products.data?.map((p) => p.id) ?? [];
  const levels = useQuery({
    queryKey: ["stock", STORE.id, ids], queryFn: () => stockLevels(STORE.id, ids), enabled: ids.length > 0, refetchInterval: 15_000,
  });
  const lots = useQuery({ queryKey: ["lots", STORE.id, EXPIRY_DAYS], queryFn: () => expiringLots(STORE.id, EXPIRY_DAYS), refetchInterval: 60_000 });
  const prices = useQueries({
    queries: ids.map((id) => ({ queryKey: ["price", STORE.id, id], queryFn: () => priceIn(STORE.id, id), refetchInterval: 60_000 })),
  });
  const pos = useQuery({ queryKey: ["purchase-orders", STORE.id], queryFn: () => purchaseOrders(STORE.id), refetchInterval: 30_000 });

  const decide = useMutation({
    mutationFn: (action: () => Promise<PurchaseOrder>) => action(),
    onSettled: () => queryClient.invalidateQueries({ queryKey: ["purchase-orders", STORE.id] }),
  });

  const priceMap = new Map(ids.map((id, i) => [id, prices[i]?.data]));
  const rows = products.data ? buildStockRows(products.data, levels.data ?? [], lots.data ?? [], priceMap) : [];
  const nameOf = new Map(products.data?.map((p) => [p.id, p.name]));
  const openPos = (pos.data ?? []).filter((p) => p.status === "SUGGESTED" || p.status === "ORDERED");

  const oldest = toPick.data?.[0];
  const oldestMin = oldest ? minutesSince(oldest.createdAt) : 0;
  const expiringSoon = (lots.data ?? []).filter((l) => l.daysLeft <= 1).reduce((n, l) => n + l.quantity, 0);

  return (
    <div className="ops">
      <div className="page-head">
        <h1>Store ops · {STORE.name}</h1>
        <StorePicker store={STORE} onChange={setStore} />
      </div>

      <section className="kpis" aria-label="Key numbers">
        <Kpi label="To pick" value={toPick.data?.length} warn={oldestMin >= LATE_AFTER_MINUTES}
          sub={oldest ? `oldest ${formatMinutes(oldestMin)}` : "none waiting"} />
        <Kpi label="Bags at the door" value={atDoor.data?.length} />
        <Kpi label="Couriers" value={stats.data && `${stats.data.available} free`}
          sub={stats.data && `${stats.data.busy} on a delivery`} />
        <Kpi label="Waiting for a courier" value={stats.data?.waitingOrders} warn={(stats.data?.waitingOrders ?? 0) > 0}
          sub={stats.data?.waitingOrders ? `oldest ${formatMinutes(Math.round(stats.data.oldestWaitSeconds / 60))}` : undefined} />
        <Kpi label="Expiring by tomorrow" value={lots.data && `${expiringSoon} items`} warn={expiringSoon > 0} />
      </section>

      <div className="ops-grid">
        <section className="card" aria-label="Live map">
          <h2>Couriers <span className="muted small">({couriers.data?.length ?? 0} online within {MAP_RADIUS / 1000} km)</span></h2>
          <Suspense fallback={<div className="map muted">Loading the map…</div>}>
            <CourierMap key={STORE.id} store={STORE} couriers={couriers.data ?? []} radiusMeters={MAP_RADIUS} />
          </Suspense>
          <p className="legend small muted"><span className="dot free" /> free <span className="dot busy" /> on a delivery</p>
          {couriers.isError && <p className="error small">Courier positions are not available right now.</p>}
        </section>

        <section className="card" aria-label="Open orders">
          <h2>Open orders</h2>
          <OrderRows orders={[...(toPick.data ?? []), ...(atDoor.data ?? [])]} />
          {(toPick.isError || atDoor.isError) && <p className="error small">Fulfillment is not answering.</p>}
        </section>
      </div>

      <section className="card" aria-label="Stock">
        <h2>Stock</h2>
        {products.isError || levels.isError ? (
          <p className="error small">Stock is not available right now.</p>
        ) : (
          <StockTable rows={rows} />
        )}
      </section>

      <section className="card" aria-label="Reorders">
        <h2>Reorders <span className="muted small">(suggested by the demand forecast)</span></h2>
        {openPos.length === 0 ? (
          <p className="muted small">{pos.isError ? "Replenishment is not answering." : "Nothing to reorder."}</p>
        ) : (
          <table className="table">
            <thead><tr><th>Product</th><th>Qty</th><th>Status</th><th>Why</th>{isBuyer && <th />}</tr></thead>
            <tbody>
              {openPos.map((po) => (
                <tr key={po.id}>
                  <td>{nameOf.get(po.productId) ?? shortId(po.productId)}</td>
                  <td>{po.quantity}</td>
                  <td><span className="badge">{po.status.toLowerCase()}</span></td>
                  <td className="muted small">{po.reason}</td>
                  {isBuyer && (
                    <td>
                      <div className="actions-cell">
                        {po.status === "SUGGESTED" && (
                          <button className="primary" disabled={decide.isPending}
                            onClick={() => decide.mutate(() => approvePurchaseOrder(po.id))}>Approve</button>
                        )}
                        <button disabled={decide.isPending} onClick={() => decide.mutate(() => cancelPurchaseOrder(po.id))}>Cancel</button>
                      </div>
                    </td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
        )}
        {decide.isError && <p className="error small" role="alert">{(decide.error as Error).message}</p>}
      </section>
    </div>
  );
}

function Kpi({ label, value, sub, warn }: { label: string; value?: number | string; sub?: string; warn?: boolean }) {
  return (
    <div className={`card kpi${warn ? " warn" : ""}`}>
      <p className="muted small">{label}</p>
      <p className="kpi-value">{value ?? "–"}</p>
      {sub && <p className="muted small">{sub}</p>}
    </div>
  );
}

/** The oldest open orders; the full list is the picker queue. */
const SHOWN_ORDERS = 8;

function OrderRows({ orders }: { orders: Order[] }) {
  if (orders.length === 0) return <p className="muted small">No open orders.</p>;
  const oldestFirst = [...orders].sort((a, b) => a.createdAt.localeCompare(b.createdAt));
  const hidden = oldestFirst.length - SHOWN_ORDERS;
  return (
    <>
      <ul className="queue compact">
        {oldestFirst.slice(0, SHOWN_ORDERS).map((o) => (
          <li key={o.id}>
            <Link to={`/picker/orders/${o.id}`}>
              <strong>{shortId(o.id)}</strong>
              <span className="muted">{itemsLabel(o)} · {formatMinutes(minutesSince(o.createdAt))}</span>
              <span className="badge">{o.status.toLowerCase()}</span>
            </Link>
          </li>
        ))}
      </ul>
      {hidden > 0 && <p className="small"><Link to="/picker">+ {hidden} more in the picker queue</Link></p>}
    </>
  );
}

function StockTable({ rows }: { rows: StockRow[] }) {
  if (rows.length === 0) return <p className="muted small">Loading…</p>;
  return (
    <table className="table">
      <thead>
        <tr><th>Product</th><th>Free</th><th>Reserved</th><th>On shelf</th><th>Next expiry</th><th>Price</th><th /></tr>
      </thead>
      <tbody>
        {rows.map((r) => (
          <tr key={r.product.id} className={r.flags.length ? "attention" : undefined}>
            <td>{r.product.name}</td>
            <td>{r.level?.available ?? "–"}</td>
            <td>{r.level?.reserved ?? "–"}</td>
            <td>{r.level?.onHand ?? "–"}</td>
            <td>{r.nextLot ? `${r.nextLot.expiresOn} (${r.expiringQuantity})` : <span className="muted">later</span>}</td>
            <td>{r.price ? formatCents(r.price.priceCents) : <span className="muted">not sold</span>}</td>
            <td>{r.flags.map((f) => <span key={f} className={`badge ${f === "markdown" ? "" : "warn"}`}>{FLAG_TEXT[f]}</span>)}</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}
