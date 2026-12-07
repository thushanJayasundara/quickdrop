import { Link } from "react-router";
import { useQuery } from "@tanstack/react-query";
import { listVenues, myRestaurantOrders } from "../api/restaurants";
import { formatCents } from "../util/money";
import { STEPS } from "../restaurants/progress";

/** The restaurants near Tikkurila (open ones first) and the customer's recent restaurant orders. */
export function RestaurantsPage() {
  const venues = useQuery({ queryKey: ["venues"], queryFn: listVenues, refetchInterval: 30_000 });
  const orders = useQuery({ queryKey: ["restaurant-orders", "mine"], queryFn: myRestaurantOrders });
  const recent = (orders.data ?? []).slice(0, 5);

  return (
    <div className="restaurants">
      <h1>Restaurants near Tikkurila</h1>
      {venues.isError && <p className="error">Could not load the restaurants.</p>}
      <div className="grid">
        {(venues.data ?? []).map((v) => (
          <Link key={v.id} to={`/restaurants/${v.id}`} className={`card tile venue${v.open ? "" : " closed"}`}>
            <h2>{v.name}</h2>
            <p className="muted">{v.cuisine} · {v.prepMinutes} min</p>
            <span className={`badge${v.open ? "" : " warn"}`}>{v.open ? "open" : "closed"}</span>
          </Link>
        ))}
      </div>

      {recent.length > 0 && (
        <section className="card">
          <h2>Your orders</h2>
          <ul className="lines">
            {recent.map((o) => (
              <li key={o.id}>
                <Link to={`/restaurants/orders/${o.id}`}>{o.venue.name}</Link>
                <span>
                  <span className="badge">{STEPS.find((s) => s.key === o.status)?.label ?? o.status.toLowerCase()}</span>
                  {" "}{formatCents(o.totalCents)}
                </span>
              </li>
            ))}
          </ul>
        </section>
      )}
    </div>
  );
}
