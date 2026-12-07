import { createContext, useContext } from "react";

/** What GET /api/me returns (the BFF reads it from the session's Keycloak tokens). */
export type Me = {
  subject: string;
  username: string;
  name: string;
  email: string;
  roles: string[];
};

export type Role = "CUSTOMER" | "PICKER" | "COURIER" | "VENUE" | "ADMIN";

export type Auth = {
  user: Me | null;
  loading: boolean;
  hasRole: (...roles: Role[]) => boolean;
  login: () => void;
  logout: () => Promise<void>;
};

export const AuthContext = createContext<Auth | null>(null);

/** Where the BFF starts the Keycloak login (authorization code + PKCE). */
export const LOGIN_URL = "/oauth2/authorization/keycloak";

export function useAuth(): Auth {
  const auth = useContext(AuthContext);
  if (!auth) throw new Error("useAuth outside AuthProvider");
  return auth;
}
