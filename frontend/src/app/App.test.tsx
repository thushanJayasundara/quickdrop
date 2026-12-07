import { describe, expect, it, vi } from "vitest";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { fakeBackend, renderApp, user } from "../test/render";

describe("the app shell", () => {
  it("offers a login when nobody is logged in", async () => {
    fakeBackend({ "/api/me": [401, { title: "Unauthorized", status: 401 }] });
    renderApp("/");

    expect(await screen.findByText("Groceries and food in minutes")).toBeInTheDocument();
    expect(screen.getAllByRole("button", { name: /log in/i }).length).toBeGreaterThan(0);
    expect(within(screen.getByRole("navigation", { name: "Main" })).queryAllByRole("link")).toHaveLength(0);
  });

  it("shows each role only its own screens", async () => {
    fakeBackend({ "/api/me": [200, user(["PICKER"], "Pekka")] });
    renderApp("/");

    expect(await screen.findByText("Hi Pekka")).toBeInTheDocument();
    const nav = screen.getByRole("navigation", { name: "Main" });
    expect(within(nav).getByRole("link", { name: "Picker" })).toBeInTheDocument();
    expect(within(nav).getByRole("link", { name: "Store ops" })).toBeInTheDocument();
    expect(within(nav).queryByRole("link", { name: "Shop" })).not.toBeInTheDocument();
    expect(within(nav).queryByRole("link", { name: "Kitchen" })).not.toBeInTheDocument();
  });

  it("a restaurant user sees only the kitchen", async () => {
    fakeBackend({ "/api/me": [200, user(["VENUE"], "Veera")] });
    renderApp("/");

    const nav = await screen.findByRole("navigation", { name: "Main" });
    expect(await within(nav).findAllByRole("link")).toHaveLength(1);
    expect(within(nav).getByRole("link", { name: "Kitchen" })).toBeInTheDocument();
  });

  it("admins see everything", async () => {
    fakeBackend({ "/api/me": [200, user(["ADMIN"])] });
    renderApp("/");

    const nav = await screen.findByRole("navigation", { name: "Main" });
    expect(await within(nav).findAllByRole("link")).toHaveLength(5);
  });

  it("a customer opening the picker screen is told it is not for them", async () => {
    fakeBackend({ "/api/me": [200, user(["CUSTOMER"])] });
    renderApp("/picker");

    expect(await screen.findByText("Not for your role")).toBeInTheDocument();
  });

  it("logging out goes through the BFF to Keycloak's logout page", async () => {
    document.cookie = "XSRF-TOKEN=t0k3n; path=/";
    const assign = vi.fn();
    vi.spyOn(window, "location", "get").mockReturnValue({ ...window.location, assign });
    const fetch = fakeBackend({
      "/api/me": [200, user(["CUSTOMER"])],
      "POST /logout": [200, { logoutUrl: "http://localhost:8081/realms/quickdrop/protocol/openid-connect/logout?x=1" }],
    });
    renderApp("/");

    await userEvent.click(await screen.findByRole("button", { name: "Log out" }));

    const logoutCall = fetch.mock.calls.find(([, init]) => init?.method === "POST");
    expect((logoutCall![1]!.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBe("t0k3n");
    expect(assign).toHaveBeenCalledWith(expect.stringContaining("/openid-connect/logout"));
  });

  it("unknown pages say so", async () => {
    fakeBackend({ "/api/me": [401, {}] });
    renderApp("/nope");
    expect(await screen.findByText("Page not found")).toBeInTheDocument();
  });
});
