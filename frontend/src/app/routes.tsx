import type { RouteObject } from "react-router";
import { RequireRole } from "../auth/RequireRole";
import { Layout } from "./Layout";
import { HomePage } from "../pages/HomePage";
import { NotFound } from "../pages/NotFound";
import { ShopPage } from "../pages/ShopPage";
import { OrderPage } from "../pages/OrderPage";
import { PickerPage } from "../pages/PickerPage";
import { PickOrderPage } from "../pages/PickOrderPage";
import { OpsPage } from "../pages/OpsPage";
import { RestaurantsPage } from "../pages/RestaurantsPage";
import { VenuePage } from "../pages/VenuePage";
import { RestaurantOrderPage } from "../pages/RestaurantOrderPage";
import { KitchenPage } from "../pages/KitchenPage";

// oxlint-disable-next-line react/only-export-components -- a route table, not a component
export const routes: RouteObject[] = [
  {
    element: <Layout />,
    children: [
      { index: true, element: <HomePage /> },
      { path: "shop", element: <RequireRole roles={["CUSTOMER", "ADMIN"]}><ShopPage /></RequireRole> },
      { path: "shop/orders/:orderId", element: <RequireRole roles={["CUSTOMER", "ADMIN"]}><OrderPage /></RequireRole> },
      { path: "picker", element: <RequireRole roles={["PICKER", "ADMIN"]}><PickerPage /></RequireRole> },
      { path: "picker/orders/:orderId", element: <RequireRole roles={["PICKER", "ADMIN"]}><PickOrderPage /></RequireRole> },
      { path: "ops", element: <RequireRole roles={["PICKER", "ADMIN"]}><OpsPage /></RequireRole> },
      { path: "restaurants", element: <RequireRole roles={["CUSTOMER", "ADMIN"]}><RestaurantsPage /></RequireRole> },
      { path: "restaurants/orders/:orderId", element: <RequireRole roles={["CUSTOMER", "ADMIN"]}><RestaurantOrderPage /></RequireRole> },
      { path: "restaurants/:venueId", element: <RequireRole roles={["CUSTOMER", "ADMIN"]}><VenuePage /></RequireRole> },
      { path: "kitchen", element: <RequireRole roles={["VENUE", "ADMIN"]}><KitchenPage /></RequireRole> },
      { path: "*", element: <NotFound /> },
    ],
  },
];
