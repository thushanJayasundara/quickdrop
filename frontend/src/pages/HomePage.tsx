import { Link } from "react-router";
import { useAuth } from "../auth/auth";
import { SCREENS } from "../app/navigation";

export function HomePage() {
  const { user, loading, hasRole, login } = useAuth();
  if (loading) return <p className="muted">Loading…</p>;

  if (!user) {
    return (
      <section className="hero">
        <h1>Groceries in minutes</h1>
        <p>quickdrop runs a dark store in Vantaa: order, watch it being picked, follow your courier live.</p>
        <button className="primary" onClick={login}>Log in to start</button>
        <p className="muted small">Demo users: customer@, picker@, courier@, admin@quickdrop.dev (password: password)</p>
      </section>
    );
  }

  const screens = SCREENS.filter((s) => hasRole(...s.roles));
  return (
    <section>
      <h1>Hi {user.name || user.username}</h1>
      {screens.length === 0 ? (
        <p className="muted">There is no screen for your role ({user.roles.join(", ")}) yet.</p>
      ) : (
        <div className="grid">
          {screens.map((s) => (
            <Link key={s.path} to={s.path} className="card tile">
              <h2>{s.label}</h2>
              <p className="muted">{s.description}</p>
            </Link>
          ))}
        </div>
      )}
    </section>
  );
}
