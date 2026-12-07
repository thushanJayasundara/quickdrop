import { NavLink, Outlet } from "react-router";
import { useAuth } from "../auth/auth";
import { SCREENS } from "./navigation";

export function Layout() {
  const { user, loading, hasRole, login, logout } = useAuth();
  const screens = SCREENS.filter((s) => hasRole(...s.roles));

  return (
    <>
      <header className="topbar">
        <NavLink to="/" className="brand">quickdrop</NavLink>
        <nav aria-label="Main">
          {screens.map((s) => (
            <NavLink key={s.path} to={s.path}>{s.label}</NavLink>
          ))}
        </nav>
        <div className="who">
          {loading ? null : user ? (
            <>
              <span title={user.roles.join(", ")}>{user.name || user.username}</span>
              <button onClick={() => void logout()}>Log out</button>
            </>
          ) : (
            <button className="primary" onClick={login}>Log in</button>
          )}
        </div>
      </header>
      <main>
        <Outlet />
      </main>
    </>
  );
}
