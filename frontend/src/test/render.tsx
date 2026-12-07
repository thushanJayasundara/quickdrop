import { render } from "@testing-library/react";
import { QueryClientProvider } from "@tanstack/react-query";
import { createMemoryRouter, RouterProvider } from "react-router";
import { vi } from "vitest";
import { AuthProvider } from "../auth/AuthContext";
import type { Me } from "../auth/auth";
import { newQueryClient } from "../app/queryClient";
import { routes } from "../app/routes";

/** Fake backend: path → [status, body]. Anything else answers 404. */
type Answer = [number, unknown];
export type Routes = Record<string, Answer | ((init?: RequestInit) => Answer | Promise<Answer>)>;

export function fakeBackend(routes: Routes) {
  return vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
    const path = typeof input === "string" ? input : input instanceof URL ? input.pathname + input.search : input.url;
    const key = `${init?.method ?? "GET"} ${path}`;
    const hit = routes[key] ?? routes[path];
    const [status, body] = typeof hit === "function" ? await hit(init) : hit ?? [404, { title: "Not Found", status: 404 }];
    return new Response(body === undefined ? null : JSON.stringify(body), {
      status, headers: { "Content-Type": "application/json" },
    });
  });
}

export const user = (roles: string[], name = "Aino"): Me => ({
  subject: "11111111-2222-4333-8444-555555555555", username: "aino@quickdrop.dev", name, email: "aino@quickdrop.dev", roles,
});

/** Renders the real app routes at a URL. */
export function renderApp(url: string) {
  const router = createMemoryRouter(routes, { initialEntries: [url] });
  return render(
    <QueryClientProvider client={newQueryClient()}>
      <AuthProvider>
        <RouterProvider router={router} />
      </AuthProvider>
    </QueryClientProvider>,
  );
}
