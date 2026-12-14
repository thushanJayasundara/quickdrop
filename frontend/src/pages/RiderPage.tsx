import { useCallback, useEffect, useRef, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  acceptOffer, arrivedAtPickup, declineOffer, delivered, goOffline, goOnline, myAssignment, myCourier, myOffer,
  offerClosed, sendLocation, type Assignment, type Courier, type Offer, type Vehicle,
} from "../api/couriers";
import { formatCents } from "../util/money";
import { DEMO_AREAS, formatDistance, localDeadline, secondsUntil, type DemoAreaId } from "../rider/offer";
import { useOfferPush, type PushStatus } from "../rider/useOfferPush";
import { shortId } from "../picker/picking";

const LOCATION_EVERY_MS = 5_000;
const OFFER_POLL_MS = 5_000; // the safety net: the push normally brings an offer within a second

/**
 * The courier's app. Go online, share where you are, and get orders OFFERED: the pay, how far the
 * ride is, and a countdown. Accept and it is yours; decline or let the time run out and the next
 * courier gets it. Then: at the pickup → (the store or kitchen hands it over) → delivered.
 */
export function RiderPage() {
  const me = useQuery({ queryKey: ["rider", "me"], queryFn: myCourier, refetchInterval: 10_000 });
  if (me.isError) return <p className="error">Could not reach the courier service.</p>;
  if (me.isPending) return <p className="muted">Loading…</p>;
  return <Rider courier={me.data} />;
}

function Rider({ courier }: { courier: Courier | null }) {
  const queryClient = useQueryClient();
  const status = courier?.status ?? "OFFLINE";
  const online = status !== "OFFLINE";
  const [where, setWhere] = useState<"gps" | DemoAreaId>("vantaa");
  const locationError = useShareLocation(online, where);

  const refreshAll = useCallback(() => {
    void queryClient.invalidateQueries({ queryKey: ["rider"] });
  }, [queryClient]);
  const push = useOfferPush(status === "AVAILABLE", refreshAll);

  return (
    <div className="rider">
      <h1>Courier</h1>
      <Shift courier={courier} onChange={refreshAll} />

      {online && (
        <section className="card rider-where">
          <label className="small">Your position{" "}
            <select value={where} onChange={(e) => setWhere(e.target.value as typeof where)}>
              <option value="gps">This device's GPS</option>
              {DEMO_AREAS.map((a) => <option key={a.id} value={a.id}>Demo: near {a.label}</option>)}
            </select>
          </label>
          {locationError && <p className="error small">{locationError}</p>}
          {status === "AVAILABLE" && <p className="muted small"><span className={`dot ${push === "live" ? "live" : ""}`} /> {pushText(push)}</p>}
        </section>
      )}

      {status === "AVAILABLE" && <OfferPanel onChange={refreshAll} />}
      {status === "BUSY" && <Delivery onChange={refreshAll} />}
      {!online && <p className="muted">Go online to get orders offered near you.</p>}
    </div>
  );
}

// ------------------------------------------------------------------ shift

function Shift({ courier, onChange }: { courier: Courier | null; onChange: () => void }) {
  const [vehicle, setVehicle] = useState<Vehicle>(courier?.vehicle ?? "BIKE");
  const status = courier?.status ?? "OFFLINE";
  const toggle = useMutation({
    mutationFn: () => (status === "OFFLINE" ? goOnline(vehicle) : goOffline()),
    onSettled: onChange,
  });
  return (
    <section className="card venue-bar">
      <strong>{courier?.name ?? "You"}</strong>
      <span className={`badge${status === "OFFLINE" ? " warn" : ""}`}>{statusText(status)}</span>
      {status === "OFFLINE" && (
        <label className="small">Vehicle{" "}
          <select value={vehicle} onChange={(e) => setVehicle(e.target.value as Vehicle)}>
            <option value="BIKE">Bike</option>
            <option value="SCOOTER">Scooter</option>
            <option value="CAR">Car</option>
          </select>
        </label>
      )}
      <button className={status === "OFFLINE" ? "primary" : ""} disabled={toggle.isPending || status === "BUSY"}
        title={status === "BUSY" ? "Finish the delivery first" : undefined} onClick={() => toggle.mutate()}>
        {status === "OFFLINE" ? "Go online" : "Go offline"}
      </button>
      {toggle.isError && <p className="error small" role="alert">{(toggle.error as Error).message}</p>}
    </section>
  );
}

// ------------------------------------------------------------------ the offer

function OfferPanel({ onChange }: { onChange: () => void }) {
  const offer = useQuery({ queryKey: ["rider", "offer"], queryFn: myOffer, refetchInterval: OFFER_POLL_MS });
  useAlertOnNewOffer(offer.data ?? null);

  if (offer.isError) return <p className="error">Could not load offers.</p>;
  if (!offer.data) {
    return (
      <section className="card">
        <h2>Waiting for orders</h2>
        <p className="muted small">Orders near you are offered one courier at a time. You will see the pay and the distance before you say yes.</p>
        <AlertsButton />
      </section>
    );
  }
  // key: a new offer starts a fresh card (countdown, error message)
  return <OfferCard key={offer.data.assignmentId} offer={offer.data} receivedAt={offer.dataUpdatedAt} onChange={onChange} />;
}

function OfferCard({ offer, receivedAt, onChange }: { offer: Offer; receivedAt: number; onChange: () => void }) {
  // The deadline is fixed when the card first appears; polling the same offer again does not move it.
  const [deadline] = useState(() => localDeadline(offer.secondsLeft, receivedAt));
  const now = useNow(1000);
  const left = secondsUntil(deadline, now);
  const [gone, setGone] = useState<string>();

  const answer = useMutation({
    mutationFn: async (yes: boolean): Promise<void> => {
      if (yes) await acceptOffer(offer.assignmentId);
      else await declineOffer(offer.assignmentId);
    },
    onError: (e) => setGone(offerClosed(e) ? "Too late: this order is no longer offered to you." : (e as Error).message),
    onSettled: onChange,
  });
  useEffect(() => {
    if (left === 0) onChange(); // time is up: the server moves the order on; fetch what is next
  }, [left, onChange]);

  const total = Math.max(1, offer.secondsLeft);
  const expired = left === 0;
  return (
    <section className="card offer-card" aria-label="New order offer" aria-live="assertive">
      <header>
        <span className="badge">{offer.orderType === "RESTAURANT" ? "Restaurant" : "Grocery"}</span>
        <span className="muted small">Order #{shortId(offer.orderId)}</span>
      </header>
      <p className="pay" aria-label="You earn">{formatCents(offer.payCents)}</p>
      <p className="trip">
        <strong>{formatDistance(offer.tripMeters)}</strong> in total
      </p>
      <ul className="lines small">
        <li><span>To {offer.pickupName ?? "the pickup"}</span><span>{formatDistance(offer.toPickupMeters)}</span></li>
        <li>
          <span>To the customer</span>
          <span>{offer.toDropoffMeters > 0 ? formatDistance(offer.toDropoffMeters) : "shown after pickup"}</span>
        </li>
      </ul>

      <div className="countdown" role="timer" aria-label={`${left} seconds left`}>
        <div className="countdown-bar" style={{ width: `${Math.min(100, (left / total) * 100)}%` }} />
      </div>
      <p className="muted small">{expired ? "Time is up" : `${left} s to decide`}</p>

      {gone ? <p className="error small" role="alert">{gone}</p> : (
        <div className="actions">
          <button className="primary" disabled={answer.isPending || expired} onClick={() => answer.mutate(true)}>Accept</button>
          <button disabled={answer.isPending || expired} onClick={() => answer.mutate(false)}>Decline</button>
        </div>
      )}
    </section>
  );
}

// ------------------------------------------------------------------ the delivery after "accept"

function Delivery({ onChange }: { onChange: () => void }) {
  const job = useQuery({ queryKey: ["rider", "assignment"], queryFn: myAssignment, refetchInterval: 3_000 });
  const step = useMutation({
    mutationFn: (a: Assignment) => (a.status === "ASSIGNED" ? arrivedAtPickup(a.id) : delivered(a.id)),
    onSettled: onChange,
  });
  const a = job.data;
  if (job.isError) return <p className="error">Could not load your delivery.</p>;
  if (!a) return <p className="muted">Loading your delivery…</p>;

  return (
    <section className="card" aria-label="Your delivery">
      <h2>Order #{shortId(a.orderId)} <span className="badge">{a.orderType === "RESTAURANT" ? "Restaurant" : "Grocery"}</span></h2>
      {a.payCents ? <p className="small">You earn <strong>{formatCents(a.payCents)}</strong>{a.tripMeters ? ` · ${formatDistance(a.tripMeters)}` : ""}</p> : null}
      <p>{deliveryText(a)}</p>
      <div className="actions">
        {a.status === "ASSIGNED" && <button className="primary" disabled={step.isPending} onClick={() => step.mutate(a)}>I'm at the pickup</button>}
        {a.status === "PICKED_UP" && <button className="primary" disabled={step.isPending} onClick={() => step.mutate(a)}>Delivered</button>}
      </div>
      {step.isError && <p className="error small" role="alert">{(step.error as Error).message}</p>}
    </section>
  );
}

function deliveryText(a: Assignment): string {
  switch (a.status) {
    case "ASSIGNED": return "Ride to the pickup.";
    case "AT_PICKUP": return "Wait at the door: the store or the kitchen hands the order over.";
    case "PICKED_UP": return "You have the order. Ride to the customer.";
    default: return a.status.toLowerCase();
  }
}

// ------------------------------------------------------------------ helpers

/** Sends the position every few seconds while online: dispatch ignores positions older than 2 minutes. */
function useShareLocation(online: boolean, where: "gps" | DemoAreaId): string | undefined {
  const [failure, setFailure] = useState<{ where: string; message: string }>();
  const noGps = where === "gps" && !("geolocation" in navigator);
  useEffect(() => {
    if (!online || noGps) return;
    let latest: { lat: number; lng: number } | undefined;
    let watch: number | undefined;
    const fail = (message: string) => setFailure({ where, message });
    if (where === "gps") {
      watch = navigator.geolocation.watchPosition(
        (p) => { latest = { lat: p.coords.latitude, lng: p.coords.longitude }; setFailure(undefined); },
        () => fail("Location is blocked for this site: allow it, or pick a demo area."),
        { enableHighAccuracy: true },
      );
    } else {
      const area = DEMO_AREAS.find((a) => a.id === where)!;
      latest = { lat: area.lat, lng: area.lng + 0.006 }; // ≈ 330 m from the store: a short ride
    }
    const send = () => {
      if (latest) sendLocation(latest.lat, latest.lng).catch((e: Error) => fail(e.message));
    };
    send();
    const timer = setInterval(send, LOCATION_EVERY_MS);
    return () => {
      clearInterval(timer);
      if (watch !== undefined) navigator.geolocation.clearWatch(watch);
    };
  }, [online, where, noGps]);
  if (!online) return undefined;
  if (noGps) return "This device has no GPS: pick a demo area.";
  return failure?.where === where ? failure.message : undefined; // an old area's problem is not shown
}

/** Buzz, flash the tab title and (if allowed) show a system notification once per new offer. */
function useAlertOnNewOffer(offer: Offer | null) {
  const latest = useRef(offer);
  useEffect(() => { latest.current = offer; });
  const id = offer?.assignmentId;
  useEffect(() => {
    const o = latest.current;
    if (!id || !o) return;
    const text = `New order: ${formatCents(o.payCents)} · ${formatDistance(o.tripMeters)}`;
    navigator.vibrate?.([200, 100, 200]);
    const title = document.title;
    document.title = `🔔 ${text}`;
    if (typeof Notification !== "undefined" && Notification.permission === "granted" && document.hidden) {
      new Notification("quickdrop", { body: text });
    }
    const restore = setTimeout(() => { document.title = title; }, 10_000);
    return () => { clearTimeout(restore); document.title = title; };
  }, [id]);
}

/** Lets the courier allow system notifications, so an offer is noticed while the tab is in the background. */
function AlertsButton() {
  const [permission, setPermission] = useState(() => (typeof Notification === "undefined" ? "denied" : Notification.permission));
  if (permission !== "default") return null;
  return (
    <button className="small" onClick={() => void Notification.requestPermission().then(setPermission)}>
      Turn on alerts for new offers
    </button>
  );
}

function useNow(everyMs: number): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const t = setInterval(() => setNow(Date.now()), everyMs);
    return () => clearInterval(t);
  }, [everyMs]);
  return now;
}

function statusText(s: Courier["status"]): string {
  return s === "OFFLINE" ? "offline" : s === "AVAILABLE" ? "online, free" : "on a delivery";
}

function pushText(s: PushStatus): string {
  switch (s) {
    case "live": return "Offers arrive instantly";
    case "connecting":
    case "reconnecting": return "Connecting for instant offers…";
    case "denied": return "Instant offers are only for couriers";
    case "off": return "Checking for offers every few seconds";
  }
}
