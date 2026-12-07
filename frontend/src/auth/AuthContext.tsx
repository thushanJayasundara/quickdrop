import type { ReactNode } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ApiError, get, post } from "../api/client";
import { AuthContext, LOGIN_URL, type Auth, type Me } from "./auth";

/** Knows who is logged in (GET /api/me) and how to log in and out through the BFF. */
export function AuthProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  const me = useQuery({
    queryKey: ["me"],
    // 401 = not logged in: a normal answer, not an error
    queryFn: () => get<Me>("/api/me").catch((e) => (e instanceof ApiError && e.status === 401 ? null : Promise.reject(e))),
    retry: false,
    staleTime: 60_000,
  });

  const user = me.data ?? null;
  const auth: Auth = {
    user,
    loading: me.isPending,
    hasRole: (...roles) => !!user && roles.some((r) => user.roles.includes(r)),
    login: () => window.location.assign(LOGIN_URL),
    logout: async () => {
      // Ends our session AND Keycloak's: the BFF answers with Keycloak's logout URL.
      const { logoutUrl } = await post<{ logoutUrl: string }>("/logout");
      queryClient.clear();
      window.location.assign(logoutUrl);
    },
  };
  return <AuthContext.Provider value={auth}>{children}</AuthContext.Provider>;
}
