import { STAGES, type TrackingUpdate } from "./types";
import type { TrackingState } from "./useOrderTracking";

/** The stage pills and one line of detail (ETA, courier position) for a tracked order. */
export function TrackingTimeline({ tracking }: { tracking: TrackingState }) {
  const { update, status, error } = tracking;
  const current = update?.stage;
  const index = STAGES.findIndex((s) => s.stage === current);

  return (
    <div className="tracking" aria-live="polite">
      <ol className="steps" aria-label="Order progress">
        {current === "CANCELLED" ? (
          <li className="step cancelled" aria-current="step">Cancelled</li>
        ) : (
          STAGES.map((s, i) => (
            <li key={s.stage} className={`step ${i < index ? "done" : i === index ? "now" : ""}`}
                aria-current={i === index ? "step" : undefined}>
              {s.label}
            </li>
          ))
        )}
      </ol>
      <p className="tracking-text">{update ? describe(update) : statusText(status)}</p>
      {error && <p className="error small">{error}</p>}
      <p className="muted small">
        <span className={`dot ${status === "live" ? "live" : ""}`} /> {statusText(status)}
      </p>
    </div>
  );
}

function describe(u: TrackingUpdate): string {
  const parts = [u.message];
  if (u.stage === "COURIER_ASSIGNED" && u.courierEta) {
    const minutes = Math.max(0, Math.round((new Date(u.courierEta).getTime() - Date.now()) / 60_000));
    parts.push(`courier at the store in about ${minutes} min`);
  }
  return parts.join(" · ");
}

function statusText(status: TrackingState["status"]): string {
  switch (status) {
    case "live": return "Live";
    case "connecting": return "Connecting…";
    case "waiting": return "Waiting for the first update…";
    case "reconnecting": return "Reconnecting…";
    case "denied": return "Not allowed";
    case "closed": return "Offline";
  }
}
