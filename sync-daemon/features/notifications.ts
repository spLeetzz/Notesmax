import type { FeatureModule } from "./registry";

// Foundation stub: routes live here and are filled in by the B3 notifications builder.
// Add routes to the `routes` array only; the id and capability list are stable.
export const notificationsModule: FeatureModule = {
  id: "notifications",
  capabilities: ["notifications"],
  routes: [],
};
