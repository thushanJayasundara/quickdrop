import type { Role } from "../auth/auth";

/** The screens of the app and who they are for (ADMIN sees everything). */
export const SCREENS: { path: string; label: string; roles: Role[]; description: string }[] = [
  { path: "/shop", label: "Shop", roles: ["CUSTOMER", "ADMIN"], description: "Groceries from the Vantaa-1 dark store, live prices, order tracking" },
  { path: "/picker", label: "Picker", roles: ["PICKER", "ADMIN"], description: "Orders to pick in walking order, short picks, pack and hand over" },
  { path: "/ops", label: "Store ops", roles: ["PICKER", "ADMIN"], description: "Stock, couriers on a live map, waiting orders" },
];
