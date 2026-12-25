/**
 * Notification mirroring for the notesmex sync daemon (KDE Connect-class).
 *
 * Phone -> desktop notifications arrive as `notification.posted` /
 * `notification.removed` events on the hub. This module keeps a small
 * in-memory ring (10-minute TTL, never persisted, never logged) so the
 * desktop Notifications sheet can list what is still live, and exposes
 * local routes for reply and dismiss that are emitted back to the paired
 * phone as targeted events.
 */

import type { DeviceStateStore } from "../device-state";
import { DESKTOP_IDENTITY, type EventEnvelope, type EventHub } from "../events";
import {
  FeatureHttpError,
  type FeatureContext,
  type FeatureModule,
  type FeatureRoute,
} from "./registry";

export const NOTIFICATION_TTL_MS = 10 * 60 * 1000;
export const NOTIFICATION_LIST_LIMIT = 50;
export const NOTIFICATION_RING_CAPACITY = 200;
export const NOTIFICATION_KEY_MAX_CHARS = 256;
export const NOTIFICATION_ID_MAX_CHARS = 128;
export const REPLY_MAX_BYTES = 4 * 1024;
export const REPLY_BODY_MAX_BYTES = 8 * 1024;
export const DISMISS_BODY_MAX_BYTES = 4 * 1024;

export const REPLY_RATE_PER_SEC = 5;
export const REPLY_BURST = 10;
export const DISMISS_RATE_PER_SEC = 10;
export const DISMISS_BURST = 20;
export const LIST_RATE_PER_SEC = 10;
export const LIST_BURST = 20;

const FIELD_LIMITS = {
  appName: 128,
  appPackage: 128,
  title: 256,
  text: 2048,
} as const;

export interface MirroredNotification {
  deviceId: string;
  key: string;
  appName: string;
  appPackage: string;
  title: string;
  text: string;
  tsMs: number;
  receivedAtMs: number;
  hasReply: boolean;
}

type PublicNotification = Omit<MirroredNotification, never>;

export interface NotificationRingOptions {
  ttlMs?: number;
  capacity?: number;
  now?: () => number;
}

function sanitizeText(value: unknown, maxChars: number): string {
  if (typeof value !== "string") return "";
  return value
    .replace(/\r\n?/g, "\n")
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, "")
    .slice(0, maxChars);
}

function normalizeKey(value: unknown): string | null {
  if (typeof value !== "string") return null;
  const key = value.trim();
  if (!key || key.length > NOTIFICATION_KEY_MAX_CHARS) return null;
  return key;
}

/** Keep only the whitelisted notification fields from a phone payload. */
export function normalizeNotification(
  deviceId: string,
  data: unknown,
  nowMs: number,
): MirroredNotification | null {
  if (!data || typeof data !== "object" || Array.isArray(data)) return null;
  const src = data as Record<string, unknown>;
  // The phone should drop sensitive notifications before sending; if one slips
  // through, never mirror its content.
  if (src.isSensitive === true) return null;
  const key = normalizeKey(src.key);
  if (!key) return null;
  let tsMs = nowMs;
  if (typeof src.tsMs === "number" && Number.isFinite(src.tsMs) && src.tsMs >= 0) {
    tsMs = Math.floor(src.tsMs);
  }
  return {
    deviceId,
    key,
    appName: sanitizeText(src.appName, FIELD_LIMITS.appName),
    appPackage: sanitizeText(src.appPackage, FIELD_LIMITS.appPackage),
    title: sanitizeText(src.title, FIELD_LIMITS.title),
    text: sanitizeText(src.text, FIELD_LIMITS.text),
    tsMs,
    receivedAtMs: nowMs,
    hasReply: src.hasReply === true,
  };
}

export class NotificationRing {
  private readonly entries: MirroredNotification[] = [];
  private readonly ttlMs: number;
  private readonly capacity: number;
  private readonly now: () => number;

  constructor(options: NotificationRingOptions = {}) {
    this.ttlMs = Math.max(0, options.ttlMs ?? NOTIFICATION_TTL_MS);
    this.capacity = Math.max(1, options.capacity ?? NOTIFICATION_RING_CAPACITY);
    this.now = options.now ?? (() => Date.now());
  }

  get size(): number {
    this.prune();
    return this.entries.length;
  }

  posted(deviceId: string, data: unknown, nowMs: number = this.now()): MirroredNotification | null {
    this.prune(nowMs);
    const entry = normalizeNotification(deviceId, data, nowMs);
    if (!entry) return null;
    const existing = this.entries.findIndex(
      (e) => e.deviceId === deviceId && e.key === entry.key,
    );
    if (existing >= 0) this.entries.splice(existing, 1);
    this.entries.push(entry);
    while (this.entries.length > this.capacity) this.entries.shift();
    return entry;
  }

  removed(deviceId: string, key: string, nowMs: number = this.now()): boolean {
    this.prune(nowMs);
    const normalized = normalizeKey(key);
    if (!normalized) return false;
    const index = this.entries.findIndex(
      (e) => e.deviceId === deviceId && e.key === normalized,
    );
    if (index < 0) return false;
    this.entries.splice(index, 1);
    return true;
  }

  removedByEvent(deviceId: string, data: unknown, nowMs: number = this.now()): boolean {
    if (!data || typeof data !== "object" || Array.isArray(data)) return false;
    const key = (data as Record<string, unknown>).key;
    if (typeof key !== "string") return false;
    return this.removed(deviceId, key, nowMs);
  }

  count(deviceId: string, nowMs: number = this.now()): number {
    this.prune(nowMs);
    let total = 0;
    for (const entry of this.entries) if (entry.deviceId === deviceId) total += 1;
    return total;
  }

  /** Newest first, optionally filtered to one device, at most `limit` rows. */
  list(
    deviceId?: string,
    limit: number = NOTIFICATION_LIST_LIMIT,
    nowMs: number = this.now(),
  ): MirroredNotification[] {
    this.prune(nowMs);
    const max = Math.max(0, Math.min(Math.floor(limit), NOTIFICATION_LIST_LIMIT));
    if (max === 0) return [];
    const out: MirroredNotification[] = [];
    for (let i = this.entries.length - 1; i >= 0 && out.length < max; i--) {
      const entry = this.entries[i];
      if (deviceId !== undefined && entry.deviceId !== deviceId) continue;
      out.push(entry);
    }
    return out;
  }

  clear(): void {
    this.entries.length = 0;
  }

  private prune(nowMs: number = this.now()): void {
    while (this.entries.length > 0 && nowMs - this.entries[0].receivedAtMs > this.ttlMs) {
      this.entries.shift();
    }
  }
}

export class TokenBucketLimiter {
  private readonly buckets = new Map<string, { tokens: number; lastMs: number }>();
  private readonly ratePerSec: number;
  private readonly burst: number;
  private readonly now: () => number;
  private readonly maxBuckets: number;

  constructor(
    ratePerSec: number,
    burst: number,
    now: () => number = () => Date.now(),
    maxBuckets: number = 256,
  ) {
    this.ratePerSec = ratePerSec;
    this.burst = Math.max(1, burst);
    this.now = now;
    this.maxBuckets = Math.max(1, maxBuckets);
  }

  take(key: string): boolean {
    const nowMs = this.now();
    let bucket = this.buckets.get(key);
    if (!bucket) {
      if (this.buckets.size >= this.maxBuckets) {
        const oldest = this.buckets.keys().next().value;
        if (oldest !== undefined) this.buckets.delete(oldest);
      }
      bucket = { tokens: this.burst, lastMs: nowMs };
      this.buckets.set(key, bucket);
    }
    const elapsedSec = Math.max(0, nowMs - bucket.lastMs) / 1000;
    bucket.tokens = Math.min(this.burst, bucket.tokens + elapsedSec * this.ratePerSec);
    bucket.lastMs = nowMs;
    if (bucket.tokens < 1) return false;
    bucket.tokens -= 1;
    return true;
  }
}

interface RingBinding {
  ring: NotificationRing;
  deviceState: DeviceStateStore;
  knownDevices: Set<string>;
}

const bindings = new WeakMap<EventHub, RingBinding>();
const subscribed = new WeakSet<EventHub>();

const replyLimiter = new TokenBucketLimiter(REPLY_RATE_PER_SEC, REPLY_BURST);
const dismissLimiter = new TokenBucketLimiter(DISMISS_RATE_PER_SEC, DISMISS_BURST);
const listLimiter = new TokenBucketLimiter(LIST_RATE_PER_SEC, LIST_BURST);

function syncCounts(binding: RingBinding): void {
  for (const deviceId of binding.knownDevices) {
    binding.deviceState.setNotificationCount(deviceId, binding.ring.count(deviceId));
  }
}

function onHubEvent(binding: RingBinding, event: EventEnvelope): void {
  if (event.to !== DESKTOP_IDENTITY || event.from === DESKTOP_IDENTITY) return;
  if (event.type === "notification.posted") {
    binding.ring.posted(event.from, event.data);
    binding.knownDevices.add(event.from);
    syncCounts(binding);
  } else if (event.type === "notification.removed") {
    binding.ring.removedByEvent(event.from, event.data);
    binding.knownDevices.add(event.from);
    syncCounts(binding);
  }
}

function attachRing(events: EventHub, deviceState: DeviceStateStore): RingBinding {
  let binding = bindings.get(events);
  if (!binding) {
    binding = { ring: new NotificationRing(), deviceState, knownDevices: new Set() };
    bindings.set(events, binding);
  } else {
    binding.deviceState = deviceState;
  }
  if (!subscribed.has(events)) {
    subscribed.add(events);
    events.onEvent((event) => onHubEvent(binding as RingBinding, event));
  }
  return binding;
}

function bindingFor(ctx: FeatureContext): RingBinding {
  return bindings.get(ctx.events) ?? attachRing(ctx.events, ctx.deviceState);
}

function readObjectBody(
  ctx: FeatureContext,
  maxBytes: number,
): Promise<Record<string, unknown>> {
  return ctx.readJson<Record<string, unknown>>(maxBytes).then((body) => {
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      throw new FeatureHttpError(400, "Invalid JSON body");
    }
    return body;
  });
}

function requireDeviceId(value: unknown): string {
  if (typeof value !== "string") throw new FeatureHttpError(400, "Missing deviceId");
  const deviceId = value.trim();
  if (!deviceId || deviceId.length > NOTIFICATION_ID_MAX_CHARS) {
    throw new FeatureHttpError(400, "Invalid deviceId");
  }
  return deviceId;
}

function requireKey(value: unknown): string {
  const key = normalizeKey(value);
  if (!key) throw new FeatureHttpError(400, "Invalid notification key");
  return key;
}

function requireKnownDevice(ctx: FeatureContext, deviceId: string): void {
  if (!ctx.deviceState.get(deviceId)) throw new FeatureHttpError(404, "Unknown device");
}

function publicView(entry: MirroredNotification): PublicNotification {
  return {
    deviceId: entry.deviceId,
    key: entry.key,
    appName: entry.appName,
    appPackage: entry.appPackage,
    title: entry.title,
    text: entry.text,
    tsMs: entry.tsMs,
    receivedAtMs: entry.receivedAtMs,
    hasReply: entry.hasReply,
  };
}

const listRoute: FeatureRoute = {
  method: "GET",
  path: "/local/notifications",
  scope: "local",
  handler: (ctx) => {
    const rawDevice = ctx.url.searchParams.get("deviceId");
    let deviceId: string | undefined;
    if (rawDevice !== null && rawDevice.trim() !== "") {
      deviceId = rawDevice.trim();
      if (deviceId.length > NOTIFICATION_ID_MAX_CHARS) {
        throw new FeatureHttpError(400, "Invalid deviceId");
      }
    }
    if (!listLimiter.take(deviceId ?? "*")) {
      throw new FeatureHttpError(429, "Too many requests");
    }
    const binding = bindingFor(ctx);
    const notifications = binding.ring
      .list(deviceId, NOTIFICATION_LIST_LIMIT)
      .map(publicView);
    syncCounts(binding);
    return ctx.json({ notifications, count: notifications.length });
  },
};

const replyRoute: FeatureRoute = {
  method: "POST",
  path: "/local/notifications/reply",
  scope: "local",
  handler: async (ctx) => {
    const body = await readObjectBody(ctx, REPLY_BODY_MAX_BYTES);
    const deviceId = requireDeviceId(body.deviceId);
    const key = requireKey(body.key);
    if (typeof body.text !== "string") throw new FeatureHttpError(400, "Reply text is required");
    const text = body.text;
    if (text.trim() === "") throw new FeatureHttpError(400, "Reply text is required");
    if (Buffer.byteLength(text, "utf8") > REPLY_MAX_BYTES) {
      throw new FeatureHttpError(413, "Reply text too large");
    }
    requireKnownDevice(ctx, deviceId);
    if (!replyLimiter.take(deviceId)) throw new FeatureHttpError(429, "Too many replies");
    const event = ctx.events.publish(DESKTOP_IDENTITY, "notification.reply", { key, text }, deviceId);
    return ctx.json({ ok: true, seq: event.seq });
  },
};

const dismissRoute: FeatureRoute = {
  method: "POST",
  path: "/local/notifications/dismiss",
  scope: "local",
  handler: async (ctx) => {
    const body = await readObjectBody(ctx, DISMISS_BODY_MAX_BYTES);
    const deviceId = requireDeviceId(body.deviceId);
    const key = requireKey(body.key);
    requireKnownDevice(ctx, deviceId);
    if (!dismissLimiter.take(deviceId)) throw new FeatureHttpError(429, "Too many dismissals");
    const event = ctx.events.publish(DESKTOP_IDENTITY, "notification.dismiss", { key }, deviceId);
    const binding = bindingFor(ctx);
    binding.knownDevices.add(deviceId);
    binding.ring.removed(deviceId, key);
    syncCounts(binding);
    return ctx.json({ ok: true, seq: event.seq });
  },
};

export const notificationsModule: FeatureModule = {
  id: "notifications",
  capabilities: ["notifications"],
  routes: [listRoute, replyRoute, dismissRoute],
  init(ctx) {
    attachRing(ctx.events, ctx.deviceState);
  },
};
