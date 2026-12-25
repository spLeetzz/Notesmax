import type { FeatureModule } from "./registry";

// Foundation stub: routes live here and are filled in by the B1 clipboard+ builder.
// Add routes to the `routes` array only; the id and capability list are stable.
export const clipboardEventsModule: FeatureModule = {
  id: "clipboard-events",
  capabilities: ["clipboard"],
  routes: [],
};
