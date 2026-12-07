import { describe, expect, it, vi } from "vitest";
import { ApiError, api } from "./client";

function respond(status: number, body?: unknown, type = "application/json") {
  return vi.spyOn(globalThis, "fetch").mockResolvedValue(
    new Response(body === undefined ? null : JSON.stringify(body), { status, headers: { "Content-Type": type } }),
  );
}

describe("api", () => {
  it("sends the CSRF cookie back as a header on changes, never a token", async () => {
    document.cookie = "XSRF-TOKEN=abc123; path=/";
    const fetch = respond(200, { ok: true });

    await api("POST", "/api/fulfillment/orders", { storeId: "s" });

    const [, init] = fetch.mock.calls[0];
    const headers = init!.headers as Record<string, string>;
    expect(headers["X-XSRF-TOKEN"]).toBe("abc123");
    expect(headers["Content-Type"]).toBe("application/json");
    expect(headers.Authorization).toBeUndefined();
    expect(init!.credentials).toBe("same-origin");
  });

  it("does not send the CSRF header on reads", async () => {
    const fetch = respond(200, []);
    await api("GET", "/api/catalog/products");
    expect((fetch.mock.calls[0][1]!.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBeUndefined();
  });

  it("turns problem JSON into an ApiError with the service's explanation", async () => {
    respond(409, { title: "Conflict", status: 409, detail: "not enough milk" }, "application/problem+json");

    const error = (await api("POST", "/api/fulfillment/orders", {}).catch((e: unknown) => e)) as ApiError;

    expect(error).toBeInstanceOf(ApiError);
    expect(error.status).toBe(409);
    expect(error.message).toBe("not enough milk");
  });

  it("returns nothing for 204", async () => {
    respond(204);
    await expect(api("PUT", "/api/couriers/me/location", { lat: 1, lng: 2 })).resolves.toBeUndefined();
  });
});
