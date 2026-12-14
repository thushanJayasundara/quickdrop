import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, renderHook } from "@testing-library/react";
import { useOfferPush, type OfferPush } from "./useOfferPush";
import { FakeWebSocket } from "../test/fakeWebSocket";

const push = (state: "OPEN" | "CLOSED"): OfferPush => ({
  courierId: "c1", state, assignmentId: "a1", orderId: "o1", reason: state === "CLOSED" ? "EXPIRED" : null,
});

describe("useOfferPush", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    FakeWebSocket.install();
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it("asks for offers once connected and hands every push to the page", () => {
    const seen: OfferPush[] = [];
    const { result } = renderHook(() => useOfferPush(true, (p) => seen.push(p), "ws://test"));
    const ws = FakeWebSocket.last();
    act(() => ws.open());
    expect(ws.sent).toEqual([{ type: "watch-offers" }]);

    act(() => ws.receive({ type: "watching-offers" }));
    expect(result.current).toBe("live");
    act(() => ws.receive({ type: "offer", offer: push("OPEN") }));
    act(() => ws.receive({ type: "offer", offer: push("CLOSED") }));
    expect(seen.map((p) => p.state)).toEqual(["OPEN", "CLOSED"]);
  });

  it("an offline courier keeps no socket open", () => {
    const { result } = renderHook(() => useOfferPush(false, () => {}, "ws://test"));
    expect(FakeWebSocket.all).toHaveLength(0);
    expect(result.current).toBe("off");
  });

  it("FORBIDDEN (not a courier) is final", () => {
    const { result } = renderHook(() => useOfferPush(true, () => {}, "ws://test"));
    act(() => FakeWebSocket.last().open());
    act(() => FakeWebSocket.last().receive({ type: "error", code: "FORBIDDEN", message: "only couriers" }));
    act(() => FakeWebSocket.last().drop());
    act(() => vi.advanceTimersByTime(60_000));
    expect(result.current).toBe("denied");
    expect(FakeWebSocket.all).toHaveLength(1);
  });

  it("a dropped connection comes back", () => {
    const { result } = renderHook(() => useOfferPush(true, () => {}, "ws://test"));
    act(() => FakeWebSocket.last().open());
    act(() => FakeWebSocket.last().drop());
    expect(result.current).toBe("reconnecting");
    act(() => vi.advanceTimersByTime(1000));
    expect(FakeWebSocket.all).toHaveLength(2);
  });
});
