import type { FeatureModule } from "./registry";

// Foundation stub: routes live here and are filled in by the B5 presence, battery, ping builder.
// Add routes to the `routes` array only; the id and capability list are stable.
export const presenceModule: FeatureModule = {
  id: "presence",
  capabilities: ["ping", "battery"],
  routes: [],
};
