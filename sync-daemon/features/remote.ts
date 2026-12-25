import type { FeatureModule } from "./registry";

// Foundation stub: routes live here and are filled in by the B7 remote input builder.
// Add routes to the `routes` array only; the id and capability list are stable.
export const remoteModule: FeatureModule = {
  id: "remote",
  capabilities: ["remote"],
  routes: [],
};
