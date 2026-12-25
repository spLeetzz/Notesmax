import type { FeatureModule } from "./registry";
import { clipboardEventsModule } from "./clipboard-events";
import { filesModule } from "./files";
import { notificationsModule } from "./notifications";
import { mediaModule } from "./media";
import { remoteModule } from "./remote";
import { shareModule } from "./share";
import { presenceModule } from "./presence";
import { commandsModule } from "./commands";

/**
 * Every feature module registered with the daemon, in capability order.
 * Feature builders edit only their own features/<name>.ts file; this list
 * stays fixed.
 */
export const featureModules: FeatureModule[] = [
  clipboardEventsModule,
  filesModule,
  notificationsModule,
  mediaModule,
  remoteModule,
  shareModule,
  presenceModule,
  commandsModule,
];

export default featureModules;
