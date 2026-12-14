import type { Role } from "../auth/auth";

/** The screens of the app and who they are for (ADMIN sees everything). */
export const SCREENS: { path: string; label: string; roles: Role[]; description: string }[] = [
  { path: "/shop", label: "Shop", roles: ["CUSTOMER", "ADMIN"], description: "Groceries from the Vantaa-1 dark store, live prices, order tracking" },
  { path: "/restaurants", label: "Restaurants", roles: ["CUSTOMER", "ADMIN"], description: "Burgers, noodles, pizza and curry near Tikkurila, delivered by our couriers" },
  { path: "/picker", label: "Picker", roles: ["PICKER", "ADMIN"], description: "Orders to pick in walking order, short picks, pack and hand over" },
  { path: "/ops", label: "Store ops", roles: ["PICKER", "ADMIN"], description: "Stock, couriers on a live map, waiting orders" },
  { path: "/rider", label: "Rider", roles: ["COURIER"], description: "Go online, get orders offered with pay and distance, accept or decline" },
  { path: "/kitchen", label: "Kitchen", roles: ["VENUE", "ADMIN"], description: "New orders to accept, food to mark ready, hand over to the courier" },
];
