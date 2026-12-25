import type { FeatureModule } from "./registry";

// Foundation stub: routes live here and are filled in by the B9 commands builder.
// Add routes to the `routes` array only; the id and capability list are stable.
export const commandsModule: FeatureModule = {
  id: "commands",
  capabilities: ["commands"],
  routes: [],
};
