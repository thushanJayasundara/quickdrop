import type { RouteObject } from "react-router";
import { RequireRole } from "../auth/RequireRole";
import { Layout } from "./Layout";
import { HomePage } from "../pages/HomePage";
import { ComingSoon } from "../pages/ComingSoon";
import { NotFound } from "../pages/NotFound";

// oxlint-disable-next-line react/only-export-components -- a route table, not a component
export const routes: RouteObject[] = [
  {
    element: <Layout />,
    children: [
      { index: true, element: <HomePage /> },
      { path: "shop", element: <RequireRole roles={["CUSTOMER", "ADMIN"]}><ComingSoon title="Shop" step="U2" /></RequireRole> },
      { path: "picker", element: <RequireRole roles={["PICKER", "ADMIN"]}><ComingSoon title="Picker" step="U3" /></RequireRole> },
      { path: "ops", element: <RequireRole roles={["PICKER", "ADMIN"]}><ComingSoon title="Store ops" step="U4" /></RequireRole> },
      { path: "*", element: <NotFound /> },
    ],
  },
];
