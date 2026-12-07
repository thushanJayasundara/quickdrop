import { Link } from "react-router";

export function NotFound() {
  return (
    <section className="card">
      <h2>Page not found</h2>
      <Link to="/">Back to the start</Link>
    </section>
  );
}
