/**
 * Runtime presence and state for paired devices plus the desktop's own
 * state (PC battery from sysfs, PC media filled in by the media feature).
 *
 * Everything here is in-memory and ephemeral: nothing is persisted, so
 * transient values such as notification counts never outlive the daemon.
 */

import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";

export const DEVICE_ONLINE_WINDOW_MS = 15_000;
export const REMOTE_ARM_IDLE_MS = 120_000;
export const PC_BATTERY_CACHE_MS = 5000;
export const DEFAULT_PC_BATTERY_ROOT = "/sys/class/power_supply";

export interface BatteryState {
  level: number;
  charging: boolean;
}

export interface MediaState {
  title?: string;
  artist?: string;
  album?: string;
  playing?: boolean;
  positionMs?: number;
  canNext?: boolean;
  canPrev?: boolean;
}

export interface DeviceRuntimeState {
  openPolls: number;
  lastSeenMs: number;
  battery: BatteryState | null;
  media: MediaState | null;
  remoteArmedAtMs: number | null;
  mediaPollAtMs: number | null;
  notificationCount: number;
}

export interface PcState {
  battery: BatteryState | null;
  media: MediaState | null;
}

export interface DeviceStateOptions {
  now?: () => number;
  /** sysfs power_supply root; `null` disables PC battery reading. */
  pcBatteryRoot?: string | null;
  pcBatteryCacheMs?: number;
  onlineWindowMs?: number;
  remoteArmIdleMs?: number;
}

/** Read the first BAT* supply under `root`, or null when absent/unreadable. */
export function readPcBattery(root: string = DEFAULT_PC_BATTERY_ROOT): BatteryState | null {
  let names: string[];
  try {
    names = readdirSync(root)
      .filter((name) => /^BAT/i.test(name))
      .sort();
  } catch {
    return null;
  }
  for (const name of names) {
    const dir = join(root, name);
    try {
      const capacity = readFileSync(join(dir, "capacity"), "utf8").trim();
      const level = Number.parseInt(capacity, 10);
      if (!/^\d+$/.test(capacity) || !Number.isFinite(level) || level < 0 || level > 100) continue;
      const status = readFileSync(join(dir, "status"), "utf8").trim().toLowerCase();
      return { level, charging: status === "charging" };
    } catch {
      // Try the next battery, if any.
    }
  }
  return null;
}

/** Validate a phone-reported battery payload; returns null when malformed. */
export function normalizeBatteryState(data: unknown): BatteryState | null {
  if (!data || typeof data !== "object" || Array.isArray(data)) return null;
  const { level, charging } = data as { level?: unknown; charging?: unknown };
  if (typeof level !== "number" || !Number.isFinite(level)) return null;
  if (level < 0 || level > 100) return null;
  if (charging !== undefined && typeof charging !== "boolean") return null;
  return { level: Math.round(level), charging: charging === true };
}

/** Keep only the known media fields from a phone-reported media.state payload. */
export function normalizeMediaState(data: unknown): MediaState | null {
  if (!data || typeof data !== "object" || Array.isArray(data)) return null;
  const src = data as Record<string, unknown>;
  const media: MediaState = {};
  for (const key of ["title", "artist", "album"] as const) {
    if (typeof src[key] === "string") media[key] = (src[key] as string).slice(0, 512);
  }
  if (typeof src.playing === "boolean") media.playing = src.playing;
  if (typeof src.positionMs === "number" && Number.isFinite(src.positionMs) && src.positionMs >= 0) {
    media.positionMs = Math.floor(src.positionMs);
  }
  if (typeof src.canNext === "boolean") media.canNext = src.canNext;
  if (typeof src.canPrev === "boolean") media.canPrev = src.canPrev;
  return media;
}

export class DeviceStateStore {
  private readonly states = new Map<string, DeviceRuntimeState>();
  private readonly now: () => number;
  private readonly onlineWindowMs: number;
  private readonly remoteArmIdleMs: number;
  private readonly pcBatteryRoot: string | null;
  private readonly pcBatteryCacheMs: number;
  private pcMedia: MediaState | null = null;
  private pcBatteryCache: { value: BatteryState | null; atMs: number } | null = null;

  constructor(options: DeviceStateOptions = {}) {
    this.now = options.now ?? (() => Date.now());
    this.onlineWindowMs = options.onlineWindowMs ?? DEVICE_ONLINE_WINDOW_MS;
    this.remoteArmIdleMs = options.remoteArmIdleMs ?? REMOTE_ARM_IDLE_MS;
    this.pcBatteryRoot =
      options.pcBatteryRoot === undefined ? DEFAULT_PC_BATTERY_ROOT : options.pcBatteryRoot;
    this.pcBatteryCacheMs = options.pcBatteryCacheMs ?? PC_BATTERY_CACHE_MS;
  }

  private ensure(deviceId: string): DeviceRuntimeState {
    let state = this.states.get(deviceId);
    if (!state) {
      state = {
        openPolls: 0,
        lastSeenMs: 0,
        battery: null,
        media: null,
        remoteArmedAtMs: null,
        mediaPollAtMs: null,
        notificationCount: 0,
      };
      this.states.set(deviceId, state);
    }
    return state;
  }

  get(deviceId: string): DeviceRuntimeState | undefined {
    return this.states.get(deviceId);
  }

  touch(deviceId: string, nowMs: number = this.now()): void {
    const state = this.ensure(deviceId);
    if (nowMs > state.lastSeenMs) state.lastSeenMs = nowMs;
  }

  openPoll(deviceId: string, nowMs: number = this.now()): void {
    const state = this.ensure(deviceId);
    state.openPolls += 1;
    this.touch(deviceId, nowMs);
  }

  closePoll(deviceId: string): void {
    const state = this.ensure(deviceId);
    state.openPolls = Math.max(0, state.openPolls - 1);
  }

  openPolls(deviceId: string): number {
    return this.states.get(deviceId)?.openPolls ?? 0;
  }

  /** True while a device holds an open event poll, or it was seen within 15 s. */
  isOnline(deviceId: string, nowMs: number = this.now()): boolean {
    const state = this.states.get(deviceId);
    if (!state) return false;
    if (state.openPolls > 0) return true;
    return state.lastSeenMs > 0 && nowMs - state.lastSeenMs <= this.onlineWindowMs;
  }

  /** True when any paired phone currently holds an open event poll. */
  anyDevicePolling(): boolean {
    for (const state of this.states.values()) if (state.openPolls > 0) return true;
    return false;
  }

  setBattery(deviceId: string, battery: BatteryState | null): void {
    this.ensure(deviceId).battery = battery;
  }

  setMedia(deviceId: string, media: MediaState | null): void {
    this.ensure(deviceId).media = media;
  }

  markMediaPoll(deviceId: string, nowMs: number = this.now()): void {
    this.ensure(deviceId).mediaPollAtMs = nowMs;
  }

  setNotificationCount(deviceId: string, count: number): void {
    this.ensure(deviceId).notificationCount = Math.max(0, Math.floor(count));
  }

  adjustNotificationCount(deviceId: string, delta: number): void {
    const state = this.ensure(deviceId);
    state.notificationCount = Math.max(0, state.notificationCount + Math.trunc(delta));
  }

  armRemote(deviceId: string, nowMs: number = this.now()): void {
    this.ensure(deviceId).remoteArmedAtMs = nowMs;
  }

  disarmRemote(deviceId: string): void {
    const state = this.states.get(deviceId);
    if (state) state.remoteArmedAtMs = null;
  }

  /** Refresh the arm timestamp while input is flowing (idle auto-disarm). */
  noteRemoteInput(deviceId: string, nowMs: number = this.now()): void {
    const state = this.states.get(deviceId);
    if (state && state.remoteArmedAtMs !== null) state.remoteArmedAtMs = nowMs;
  }

  /** Armed and recently active; an idle arm expires after 120 s. */
  isRemoteArmed(deviceId: string, nowMs: number = this.now()): boolean {
    const state = this.states.get(deviceId);
    if (!state || state.remoteArmedAtMs === null) return false;
    if (nowMs - state.remoteArmedAtMs > this.remoteArmIdleMs) {
      state.remoteArmedAtMs = null;
      return false;
    }
    return true;
  }

  setPcMedia(media: MediaState | null): void {
    this.pcMedia = media;
  }

  pcBattery(nowMs: number = this.now()): BatteryState | null {
    if (!this.pcBatteryRoot) return null;
    if (
      this.pcBatteryCache &&
      nowMs >= this.pcBatteryCache.atMs &&
      nowMs - this.pcBatteryCache.atMs < this.pcBatteryCacheMs
    ) {
      return this.pcBatteryCache.value;
    }
    const value = readPcBattery(this.pcBatteryRoot);
    this.pcBatteryCache = { value, atMs: nowMs };
    return value;
  }

  pcState(nowMs: number = this.now()): PcState {
    return { battery: this.pcBattery(nowMs), media: this.pcMedia };
  }

  remove(deviceId: string): void {
    this.states.delete(deviceId);
  }

  clear(): void {
    this.states.clear();
  }
}
