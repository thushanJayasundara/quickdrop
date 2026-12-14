import { useEffect, useRef, useState } from "react";

export type OfferPush = {
  courierId: string;
  state: "OPEN" | "CLOSED";
  /** CLOSED only: ACCEPTED, DECLINED, EXPIRED, OFFLINE or CANCELLED */
  reason?: string | null;
  assignmentId: string;
  orderId: string;
};

export type PushStatus = "off" | "connecting" | "live" | "reconnecting" | "denied";

const MAX_RECONNECTS = 5;

/**
 * Hears about offers the moment courier-service makes them: notification-service pushes
 * {"type":"offer"} over the same WebSocket the customer's tracking uses (via the BFF, so the
 * session cookie opens it). The push only says "something changed": the page then asks
 * courier-service for the offer itself, so a lost or repeated push does no harm.
 *
 * enabled = false (offline courier) keeps no socket open.
 */
export function useOfferPush(enabled: boolean, onOffer: (push: OfferPush) => void, url = defaultUrl()): PushStatus {
  const [status, setStatus] = useState<PushStatus>("off");
  const callback = useRef(onOffer);
  useEffect(() => { callback.current = onOffer; }, [onOffer]);

  useEffect(() => {
    if (!enabled) return;
    let socket: WebSocket | null = null;
    let stopped = false;
    let reconnects = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;

    const connect = () => {
      setStatus(reconnects === 0 ? "connecting" : "reconnecting");
      socket = new WebSocket(url);
      socket.onopen = () => {
        reconnects = 0;
        socket?.send(JSON.stringify({ type: "watch-offers" }));
      };
      socket.onmessage = (event) => {
        const msg = JSON.parse(String(event.data));
        if (msg.type === "watching-offers") setStatus("live");
        else if (msg.type === "offer" && msg.offer) callback.current(msg.offer as OfferPush);
        else if (msg.type === "error" && msg.code === "FORBIDDEN") {
          stopped = true;
          setStatus("denied");
          socket?.close();
        }
      };
      socket.onclose = () => {
        if (stopped) return;
        if (reconnects >= MAX_RECONNECTS) {
          setStatus("off"); // polling still finds offers, only a few seconds later
          return;
        }
        reconnects++;
        setStatus("reconnecting");
        timer = setTimeout(connect, 500 * 2 ** reconnects); // 1 s, 2 s, 4 s, ...
      };
    };

    connect();
    return () => {
      stopped = true;
      clearTimeout(timer);
      socket?.close();
      setStatus("off");
    };
  }, [enabled, url]);

  return enabled ? status : "off";
}

function defaultUrl() {
  return `${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/ws/tracking`;
}
