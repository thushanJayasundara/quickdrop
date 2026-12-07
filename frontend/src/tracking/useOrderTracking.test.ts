import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, renderHook } from "@testing-library/react";
import { useOrderTracking } from "./useOrderTracking";
import { FakeWebSocket } from "../test/fakeWebSocket";

const ORDER = "fcb56641-f048-4894-99d0-c940a2ef37d8";
const picture = (stage: string, updatedAt: string) => ({
  orderId: ORDER, stage, message: stage, orderStatus: "x", deliveryStatus: "NONE", updatedAt,
});

describe("useOrderTracking", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    FakeWebSocket.install();
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it("subscribes once the socket is open, then follows the order", () => {
    const { result } = renderHook(() => useOrderTracking(ORDER, "ws://test/ws/tracking"));
    const ws = FakeWebSocket.last();
    expect(result.current.status).toBe("connecting");

    act(() => ws.open());
    expect(ws.sent).toEqual([{ type: "subscribe", orderId: ORDER }]);

    act(() => ws.receive({ type: "snapshot", order: picture("PICKING", "2026-12-07T10:00:00Z") }));
    expect(result.current.update?.stage).toBe("PICKING");
    act(() => ws.receive({ type: "update", order: picture("PACKED", "2026-12-07T10:01:00Z") }));
    expect(result.current).toMatchObject({ status: "live", update: { stage: "PACKED" } });
  });

  it("keeps the newer picture when an older one arrives late", () => {
    const { result } = renderHook(() => useOrderTracking(ORDER, "ws://test"));
    const ws = FakeWebSocket.last();
    act(() => ws.open());
    act(() => ws.receive({ type: "update", order: picture("PACKED", "2026-12-07T10:01:00Z") }));
    act(() => ws.receive({ type: "snapshot", order: picture("PLACED", "2026-12-07T10:00:00Z") }));
    expect(result.current.update?.stage).toBe("PACKED");
  });

  it("right after checkout the order is not known yet: it asks again a second later", () => {
    const { result } = renderHook(() => useOrderTracking(ORDER, "ws://test"));
    const ws = FakeWebSocket.last();
    act(() => ws.open());
    act(() => ws.receive({ type: "error", orderId: ORDER, code: "NOT_FOUND", message: "not yet" }));
    expect(result.current.status).toBe("waiting");

    act(() => vi.advanceTimersByTime(1000));
    expect(ws.sent).toHaveLength(2);
  });

  it("FORBIDDEN is final", () => {
    const { result } = renderHook(() => useOrderTracking(ORDER, "ws://test"));
    const ws = FakeWebSocket.last();
    act(() => ws.open());
    act(() => ws.receive({ type: "error", code: "FORBIDDEN", message: "you may not watch this order" }));
    act(() => ws.drop());
    act(() => vi.advanceTimersByTime(60_000));
    expect(result.current.status).toBe("denied");
    expect(FakeWebSocket.all).toHaveLength(1);
  });

  it("a dropped connection is opened again with growing pauses", () => {
    const { result } = renderHook(() => useOrderTracking(ORDER, "ws://test"));
    act(() => FakeWebSocket.last().open());
    act(() => FakeWebSocket.last().drop());
    expect(result.current.status).toBe("reconnecting");

    act(() => vi.advanceTimersByTime(999));
    expect(FakeWebSocket.all).toHaveLength(1);
    act(() => vi.advanceTimersByTime(1));
    expect(FakeWebSocket.all).toHaveLength(2);
    act(() => FakeWebSocket.last().open());
    expect(FakeWebSocket.last().sent).toEqual([{ type: "subscribe", orderId: ORDER }]);
  });

  it("closes the socket when the page is left", () => {
    const { unmount } = renderHook(() => useOrderTracking(ORDER, "ws://test"));
    const ws = FakeWebSocket.last();
    act(() => ws.open());
    unmount();
    expect(ws.readyState).toBe(FakeWebSocket.CLOSED);
  });
});
