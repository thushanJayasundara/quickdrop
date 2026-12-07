import type { ReactNode } from "react";
import { useAuth, type Role } from "./auth";

/**
 * Shows the page only to the right roles. This is about a good screen, not security:
 * every service checks the token and the roles again for every call.
 */
export function RequireRole({ roles, children }: { roles: Role[]; children: ReactNode }) {
  const { user, hasRole, login } = useAuth();
  if (!user) {
    return (
      <section className="card">
        <h2>Please log in</h2>
        <p>This page needs a quickdrop account.</p>
        <button className="primary" onClick={login}>Log in</button>
      </section>
    );
  }
  if (!hasRole(...roles)) {
    return (
      <section className="card">
        <h2>Not for your role</h2>
        <p className="muted">This page is for: {roles.join(", ")}. You are: {user.roles.join(", ") || "no role"}.</p>
      </section>
    );
  }
  return <>{children}</>;
}
