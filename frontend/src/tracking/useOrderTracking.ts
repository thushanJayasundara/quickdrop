import { useEffect, useState } from "react";
import type { TrackingUpdate } from "./types";

export type TrackingState = {
  update: TrackingUpdate | null;
  /** connecting → live; waiting = the order's first event is still on its way. */
  status: "connecting" | "waiting" | "live" | "reconnecting" | "denied" | "closed";
  error?: string;
};

const RETRY_NOT_FOUND_MS = 1000;
const MAX_RECONNECTS = 5;

/**
 * Follows one order live over the WebSocket of notification-service (through the BFF, same
 * origin, so the session cookie opens it). Rules from the server's protocol:
 * - every message is the full picture: keep the one with the newest updatedAt;
 * - NOT_FOUND right after checkout is normal: subscribe again a second later;
 * - FORBIDDEN is final; a dropped connection is retried with growing pauses.
 */
export function useOrderTracking(orderId: string | undefined, url = defaultUrl()): TrackingState {
  // The state remembers which order it belongs to: switching orders starts from "connecting"
  // without resetting state inside the effect.
  const [tracked, setTracked] = useState<{ orderId?: string } & TrackingState>({ update: null, status: "connecting" });
  const setState = (fn: (s: TrackingState) => TrackingState) =>
    setTracked((t) => ({ orderId, ...fn(t.orderId === orderId ? t : { update: null, status: "connecting" }) }));

  useEffect(() => {
    if (!orderId) return;
    let socket: WebSocket | null = null;
    let stopped = false;
    let reconnects = 0;
    const timers = new Set<ReturnType<typeof setTimeout>>();
    const later = (fn: () => void, ms: number) => {
      const t = setTimeout(() => { timers.delete(t); fn(); }, ms);
      timers.add(t);
    };

    const subscribe = () => {
      if (socket?.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ type: "subscribe", orderId }));
    };

    const connect = () => {
      socket = new WebSocket(url);
      socket.onopen = () => {
        reconnects = 0;
        subscribe();
      };
      socket.onmessage = (event) => {
        const msg = JSON.parse(String(event.data));
        if (msg.type === "error") {
          if (msg.code === "NOT_FOUND") {
            setState((s) => ({ ...s, status: "waiting" }));
            later(subscribe, RETRY_NOT_FOUND_MS);
          } else {
            stopped = msg.code === "FORBIDDEN";
            setState((s) => ({ ...s, status: stopped ? "denied" : s.status, error: msg.message }));
          }
          return;
        }
        if ((msg.type === "snapshot" || msg.type === "update") && msg.order?.orderId === orderId) {
          const next = msg.order as TrackingUpdate;
          setState((s) =>
            s.update && next.updatedAt < s.update.updatedAt
              ? { ...s, status: "live" } // an older picture arrived late: keep ours
              : { update: next, status: "live" },
          );
        }
      };
      socket.onclose = () => {
        if (stopped) return;
        if (reconnects >= MAX_RECONNECTS) {
          setState((s) => ({ ...s, status: "closed", error: "Lost the live connection. Reload the page to try again." }));
          return;
        }
        reconnects++;
        setState((s) => ({ ...s, status: "reconnecting" }));
        later(connect, 500 * 2 ** reconnects); // 1 s, 2 s, 4 s, ...
      };
    };

    connect();
    return () => {
      stopped = true;
      timers.forEach(clearTimeout);
      socket?.close();
    };
    // setState only touches React state through a stable setter: listing it would reconnect for nothing
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [orderId, url]);

  if (tracked.orderId !== orderId) return { update: null, status: "connecting" };
  return { update: tracked.update, status: tracked.status, error: tracked.error };
}

function defaultUrl() {
  return `${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/ws/tracking`;
}
