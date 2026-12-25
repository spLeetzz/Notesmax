/**
 * Remote input (phone = touchpad + keyboard for this PC).
 *
 * - POST /api/remote/input     phone -> PC pointer/click/scroll/key/text,
 *                              accepted only while the device is armed,
 *                              4 KiB body cap, 120 events/s burst 60.
 * - POST /local/remote/arm     desktop arms/disarms one paired device.
 * - GET  /local/remote/status  provider capability flags + armed state.
 *
 * Every host command is an argv array passed straight to the OS (never a
 * shell string); typed text is always placed after `--`.
 */

import { accessSync, constants } from "node:fs";
import { join } from "node:path";
import { REMOTE_ARM_IDLE_MS } from "../device-state";
import {
  FeatureHttpError,
  type FeatureContext,
  type FeatureModule,
  type FeatureRoute,
} from "./registry";

export const REMOTE_INPUT_MAX_BYTES = 4 * 1024;
export const REMOTE_TEXT_MAX_BYTES = 4 * 1024;
export const REMOTE_RATE_LIMIT_PER_SEC = 120;
export const REMOTE_RATE_BURST = 60;

const ARM_BODY_MAX_BYTES = 1024;
const COMMAND_TIMEOUT_MS = 2000;
const GEOMETRY_CACHE_MS = 1500;
const CURSOR_CACHE_MS = 5000;
const MAX_SCROLL_STEPS = 50;
const MAX_MOVE_DELTA = 10_000;
const MAX_ABSOLUTE_COORD = 100_000;

const KEY_SYMBOL_RE = /^[A-Za-z][A-Za-z0-9_+]{0,31}$/;
const DEVICE_ID_RE = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/;

export interface RemoteCapabilities {
  pointer: boolean;
  clicks: boolean;
  scroll: boolean;
  keys: boolean;
  text: boolean;
}

type EnvMap = Record<string, string | undefined>;

export interface CommandResult {
  code: number;
  stdout: string;
  stderr: string;
}

export type CommandRunner = (argv: string[], env: EnvMap) => Promise<CommandResult>;

/** The host tool is missing or cannot work (e.g. uinput permission). */
export class RemoteProviderUnavailableError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "RemoteProviderUnavailableError";
  }
}

/** The host tool ran but failed, or the input was rejected by the provider. */
export class RemoteProviderExecutionError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "RemoteProviderExecutionError";
  }
}

export type RemoteClickButton = "left" | "right" | "middle";

export type RemoteMoveTarget =
  | { relative: true; dx: number; dy: number }
  | { relative: false; x: number; y: number };

export type RemoteInput =
  | ({ kind: "move" } & RemoteMoveTarget)
  | { kind: "click"; button: RemoteClickButton }
  | { kind: "scroll"; dx: number; dy: number }
  | { kind: "key"; key: string }
  | { kind: "text"; text: string };

const CLICK_CODES: Record<RemoteClickButton, string> = {
  left: "0xC0",
  right: "0xC1",
  middle: "0xC2",
};

const WHEEL_UP = "0x40";
const WHEEL_DOWN = "0x41";
const WHEEL_LEFT = "0x42";
const WHEEL_RIGHT = "0x43";

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function isFiniteNumber(value: unknown): value is number {
  return typeof value === "number" && Number.isFinite(value);
}

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value));
}

function isExecutableFile(path: string): boolean {
  try {
    accessSync(path, constants.X_OK);
    return true;
  } catch {
    return false;
  }
}

export function commandExists(command: string, env: EnvMap): boolean {
  if (command.includes("/")) return isExecutableFile(command);
  const pathValue = env.PATH ?? env.Path ?? "";
  for (const dir of pathValue.split(":")) {
    if (!dir) continue;
    if (isExecutableFile(join(dir, command))) return true;
  }
  return false;
}

function spawnEnv(env: EnvMap): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [key, value] of Object.entries(env)) {
    if (typeof value === "string") out[key] = value;
  }
  return out;
}

const defaultRunner: CommandRunner = async (argv, env) => {
  const proc = Bun.spawn(argv, {
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
    env: spawnEnv(env),
  });
  const timer = setTimeout(() => {
    try {
      proc.kill();
    } catch {
      // Process may have exited already.
    }
  }, COMMAND_TIMEOUT_MS);
  try {
    const [stdout, stderr, code] = await Promise.all([
      new Response(proc.stdout).text(),
      new Response(proc.stderr).text(),
      proc.exited,
    ]);
    return { code, stdout, stderr };
  } finally {
    clearTimeout(timer);
  }
};

export interface MonitorBounds {
  minX: number;
  minY: number;
  maxX: number;
  maxY: number;
}

/** Bounding box of every monitor in `hyprctl monitors -j` output. */
export function parseMonitorBounds(value: unknown): MonitorBounds | null {
  if (!Array.isArray(value) || value.length === 0) return null;
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const raw of value) {
    if (!isRecord(raw)) continue;
    const { x, y, width, height } = raw;
    if (!isFiniteNumber(x) || !isFiniteNumber(y) || !isFiniteNumber(width) || !isFiniteNumber(height)) {
      continue;
    }
    if (width <= 0 || height <= 0) continue;
    minX = Math.min(minX, x);
    minY = Math.min(minY, y);
    maxX = Math.max(maxX, x + width - 1);
    maxY = Math.max(maxY, y + height - 1);
  }
  if (!Number.isFinite(minX) || !Number.isFinite(minY)) return null;
  return { minX, minY, maxX, maxY };
}

export interface HyprlandProviderOptions {
  runner?: CommandRunner;
  env?: EnvMap;
  hyprctl?: string;
  ydotool?: string;
  now?: () => number;
  geometryCacheMs?: number;
  cursorCacheMs?: number;
}

/**
 * Pointer + click + scroll provider for Hyprland.
 * Cursor moves use `hyprctl dispatch movecursor <x> <y>` against the
 * monitor geometry from `hyprctl monitors -j`; clicks and wheel steps use
 * `ydotool click <code>`.
 */
export class HyprlandInputProvider {
  readonly name = "hyprland";
  private readonly runner: CommandRunner;
  private readonly env: EnvMap;
  private readonly hyprctl: string;
  private readonly ydotool: string;
  private readonly now: () => number;
  private readonly geometryCacheMs: number;
  private readonly cursorCacheMs: number;
  private boundsCache: { value: MonitorBounds; atMs: number } | null = null;
  private cursorCache: { x: number; y: number; atMs: number } | null = null;
  private ydotoolBroken = false;

  constructor(options: HyprlandProviderOptions = {}) {
    this.runner = options.runner ?? defaultRunner;
    this.env = options.env ?? process.env;
    this.hyprctl = options.hyprctl ?? "hyprctl";
    this.ydotool = options.ydotool ?? "ydotool";
    this.now = options.now ?? (() => Date.now());
    this.geometryCacheMs = options.geometryCacheMs ?? GEOMETRY_CACHE_MS;
    this.cursorCacheMs = options.cursorCacheMs ?? CURSOR_CACHE_MS;
  }

  private hasHyprctl(): boolean {
    return commandExists(this.hyprctl, this.env);
  }

  private hasYdotool(): boolean {
    return commandExists(this.ydotool, this.env);
  }

  capabilities(): RemoteCapabilities {
    const clicks = this.hasYdotool() && !this.ydotoolBroken;
    return {
      pointer: this.hasHyprctl(),
      clicks,
      scroll: clicks,
      keys: false,
      text: false,
    };
  }

  private async exec(argv: string[]): Promise<CommandResult> {
    try {
      return await this.runner(argv, this.env);
    } catch (e) {
      throw new RemoteProviderExecutionError(e instanceof Error ? e.message : String(e));
    }
  }

  private async monitorBounds(): Promise<MonitorBounds> {
    const now = this.now();
    if (this.boundsCache && now - this.boundsCache.atMs < this.geometryCacheMs) {
      return this.boundsCache.value;
    }
    const res = await this.exec([this.hyprctl, "monitors", "-j"]);
    if (res.code !== 0) {
      throw new RemoteProviderUnavailableError("hyprctl monitors failed");
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(res.stdout);
    } catch {
      throw new RemoteProviderUnavailableError("hyprctl returned invalid monitor geometry");
    }
    const bounds = parseMonitorBounds(parsed);
    if (!bounds) throw new RemoteProviderUnavailableError("no Hyprland monitors reported");
    this.boundsCache = { value: bounds, atMs: now };
    return bounds;
  }

  private async cursorPosition(bounds: MonitorBounds): Promise<{ x: number; y: number }> {
    const now = this.now();
    if (this.cursorCache && now - this.cursorCache.atMs < this.cursorCacheMs) {
      return { x: this.cursorCache.x, y: this.cursorCache.y };
    }
    try {
      const res = await this.exec([this.hyprctl, "cursorpos"]);
      if (res.code === 0) {
        const match = /^\s*(-?\d+)\s*,\s*(-?\d+)\s*$/.exec(res.stdout);
        if (match) {
          const pos = { x: Number(match[1]), y: Number(match[2]) };
          this.cursorCache = { ...pos, atMs: now };
          return pos;
        }
      }
    } catch {
      // Fall back to the centre of the monitor layout.
    }
    return {
      x: Math.round((bounds.minX + bounds.maxX) / 2),
      y: Math.round((bounds.minY + bounds.maxY) / 2),
    };
  }

  async move(target: RemoteMoveTarget): Promise<void> {
    if (!this.hasHyprctl()) {
      throw new RemoteProviderUnavailableError("Pointer control unavailable: hyprctl not found");
    }
    const bounds = await this.monitorBounds();
    let x: number;
    let y: number;
    if (target.relative) {
      const current = await this.cursorPosition(bounds);
      x = current.x + target.dx;
      y = current.y + target.dy;
    } else {
      x = target.x;
      y = target.y;
    }
    x = clamp(Math.round(x), bounds.minX, bounds.maxX);
    y = clamp(Math.round(y), bounds.minY, bounds.maxY);
    const res = await this.exec([
      this.hyprctl,
      "dispatch",
      "movecursor",
      String(x),
      String(y),
    ]);
    if (res.code !== 0) {
      throw new RemoteProviderExecutionError("hyprctl movecursor failed");
    }
    this.cursorCache = { x, y, atMs: this.now() };
  }

  private async clickCode(code: string): Promise<void> {
    if (!this.hasYdotool()) {
      throw new RemoteProviderUnavailableError("Clicks unavailable: ydotool not found");
    }
    if (this.ydotoolBroken) {
      throw new RemoteProviderUnavailableError("Clicks unavailable: ydotool failed (uinput permission)");
    }
    const res = await this.exec([this.ydotool, "click", code]);
    if (res.code !== 0) {
      this.ydotoolBroken = true;
      throw new RemoteProviderUnavailableError("Clicks unavailable: ydotool failed (uinput permission)");
    }
  }

  async click(button: RemoteClickButton): Promise<void> {
    await this.clickCode(CLICK_CODES[button]);
  }

  async scroll(dx: number, dy: number): Promise<void> {
    if (!this.hasYdotool()) {
      throw new RemoteProviderUnavailableError("Scrolling unavailable: ydotool not found");
    }
    if (this.ydotoolBroken) {
      throw new RemoteProviderUnavailableError("Scrolling unavailable: ydotool failed (uinput permission)");
    }
    const steps: string[] = [];
    for (let i = 0; i < Math.abs(dy); i++) steps.push(dy > 0 ? WHEEL_DOWN : WHEEL_UP);
    for (let i = 0; i < Math.abs(dx); i++) steps.push(dx > 0 ? WHEEL_RIGHT : WHEEL_LEFT);
    for (const code of steps.slice(0, MAX_SCROLL_STEPS)) {
      await this.clickCode(code);
    }
  }
}

export interface WtypeProviderOptions {
  runner?: CommandRunner;
  env?: EnvMap;
  wtype?: string;
}

/**
 * Keyboard + text provider using `wtype` (virtual keyboard on Wayland).
 * Keysyms go through `wtype -k <keySym>` and text is passed after `--`.
 */
export class WtypeInputProvider {
  readonly name = "wtype";
  private readonly runner: CommandRunner;
  private readonly env: EnvMap;
  private readonly wtype: string;

  constructor(options: WtypeProviderOptions = {}) {
    this.runner = options.runner ?? defaultRunner;
    this.env = options.env ?? process.env;
    this.wtype = options.wtype ?? "wtype";
  }

  private hasWtype(): boolean {
    return commandExists(this.wtype, this.env);
  }

  capabilities(): RemoteCapabilities {
    const available = this.hasWtype();
    return {
      pointer: false,
      clicks: false,
      scroll: false,
      keys: available,
      text: available,
    };
  }

  private async exec(argv: string[]): Promise<CommandResult> {
    try {
      return await this.runner(argv, this.env);
    } catch (e) {
      throw new RemoteProviderExecutionError(e instanceof Error ? e.message : String(e));
    }
  }

  async key(keySym: string): Promise<void> {
    if (!KEY_SYMBOL_RE.test(keySym)) {
      throw new RemoteProviderExecutionError("Invalid key symbol");
    }
    if (!this.hasWtype()) {
      throw new RemoteProviderUnavailableError("Keyboard input unavailable: wtype not found");
    }
    const res = await this.exec([this.wtype, "-k", keySym]);
    if (res.code !== 0) {
      throw new RemoteProviderExecutionError("wtype key failed");
    }
  }

  async text(text: string): Promise<void> {
    if (text.length === 0 || text.startsWith("-") || text.includes("\0")) {
      throw new RemoteProviderExecutionError("Invalid text");
    }
    if (Buffer.byteLength(text, "utf8") > REMOTE_TEXT_MAX_BYTES) {
      throw new RemoteProviderExecutionError("Text exceeds 4 KiB");
    }
    if (!this.hasWtype()) {
      throw new RemoteProviderUnavailableError("Text input unavailable: wtype not found");
    }
    const res = await this.exec([this.wtype, "--", text]);
    if (res.code !== 0) {
      throw new RemoteProviderExecutionError("wtype text failed");
    }
  }
}

function mergeCapabilities(...list: RemoteCapabilities[]): RemoteCapabilities {
  return {
    pointer: list.some((c) => c.pointer),
    clicks: list.some((c) => c.clicks),
    scroll: list.some((c) => c.scroll),
    keys: list.some((c) => c.keys),
    text: list.some((c) => c.text),
  };
}

/** Per-device token bucket (capacity `burst`, refill `ratePerSec`). */
export class TokenBucket {
  private readonly buckets = new Map<string, { tokens: number; updatedAtMs: number }>();

  constructor(
    private readonly ratePerSec: number,
    private readonly burst: number,
    private readonly now: () => number = () => Date.now(),
  ) {}

  take(key: string): boolean {
    const now = this.now();
    let bucket = this.buckets.get(key);
    if (!bucket) {
      bucket = { tokens: this.burst, updatedAtMs: now };
      this.buckets.set(key, bucket);
    }
    const elapsedMs = Math.max(0, now - bucket.updatedAtMs);
    bucket.tokens = Math.min(this.burst, bucket.tokens + (elapsedMs * this.ratePerSec) / 1000);
    bucket.updatedAtMs = now;
    if (bucket.tokens >= 1) {
      bucket.tokens -= 1;
      return true;
    }
    return false;
  }

  reset(): void {
    this.buckets.clear();
  }
}

type ParseResult = { ok: true; input: RemoteInput } | { ok: false; error: string };

function bad(error: string): ParseResult {
  return { ok: false, error };
}

const KIND_FIELDS: Record<string, readonly string[]> = {
  move: ["kind", "x", "y", "dx", "dy"],
  click: ["kind", "button"],
  scroll: ["kind", "dx", "dy"],
  key: ["kind", "key"],
  text: ["kind", "text"],
};

/** Validate one remote-input payload; unknown kinds and fields are rejected. */
export function parseRemoteInput(raw: unknown): ParseResult {
  if (!isRecord(raw)) return bad("Body must be a JSON object");
  const kind = raw.kind;
  if (typeof kind !== "string" || !(kind in KIND_FIELDS)) {
    return bad("kind must be one of move, click, scroll, key, text");
  }
  const allowed = KIND_FIELDS[kind];
  for (const field of Object.keys(raw)) {
    if (!allowed.includes(field)) return bad(`Unknown field: ${field}`);
  }
  switch (kind) {
    case "move": {
      const hasAbs = raw.x !== undefined || raw.y !== undefined;
      const hasRel = raw.dx !== undefined || raw.dy !== undefined;
      if (hasAbs && hasRel) return bad("Provide either x/y or dx/dy, not both");
      if (hasAbs) {
        if (!isFiniteNumber(raw.x) || !isFiniteNumber(raw.y)) {
          return bad("x and y must be finite numbers");
        }
        if (
          raw.x < 0 ||
          raw.y < 0 ||
          raw.x > MAX_ABSOLUTE_COORD ||
          raw.y > MAX_ABSOLUTE_COORD
        ) {
          return bad("x and y are out of range");
        }
        return { ok: true, input: { kind: "move", relative: false, x: Math.round(raw.x), y: Math.round(raw.y) } };
      }
      if (hasRel) {
        if (!isFiniteNumber(raw.dx) || !isFiniteNumber(raw.dy)) {
          return bad("dx and dy must be finite numbers");
        }
        if (Math.abs(raw.dx) > MAX_MOVE_DELTA || Math.abs(raw.dy) > MAX_MOVE_DELTA) {
          return bad("dx and dy are out of range");
        }
        return { ok: true, input: { kind: "move", relative: true, dx: Math.round(raw.dx), dy: Math.round(raw.dy) } };
      }
      return bad("move requires x/y or dx/dy");
    }
    case "click": {
      const button = raw.button === undefined ? "left" : raw.button;
      if (button !== "left" && button !== "right" && button !== "middle") {
        return bad("button must be left, right, or middle");
      }
      return { ok: true, input: { kind: "click", button } };
    }
    case "scroll": {
      const dx = raw.dx === undefined ? 0 : raw.dx;
      const dy = raw.dy === undefined ? 0 : raw.dy;
      if (!isFiniteNumber(dx) || !isFiniteNumber(dy)) {
        return bad("dx and dy must be finite numbers");
      }
      const rdx = Math.round(dx);
      const rdy = Math.round(dy);
      if (Math.abs(rdx) + Math.abs(rdy) > MAX_SCROLL_STEPS) {
        return bad("scroll is out of range");
      }
      if (rdx === 0 && rdy === 0) return bad("scroll requires a non-zero dx or dy");
      return { ok: true, input: { kind: "scroll", dx: rdx, dy: rdy } };
    }
    case "key": {
      if (typeof raw.key !== "string" || !KEY_SYMBOL_RE.test(raw.key)) {
        return bad("key must be a key symbol such as Return or Escape");
      }
      return { ok: true, input: { kind: "key", key: raw.key } };
    }
    case "text": {
      if (typeof raw.text !== "string") return bad("text must be a string");
      if (raw.text.length === 0) return bad("text must not be empty");
      if (raw.text.includes("\0")) return bad("text must not contain NUL");
      if (raw.text.startsWith("-")) return bad("text must not start with '-'");
      if (Buffer.byteLength(raw.text, "utf8") > REMOTE_TEXT_MAX_BYTES) {
        return bad("text exceeds 4 KiB");
      }
      return { ok: true, input: { kind: "text", text: raw.text } };
    }
    default:
      return bad("Unknown input kind");
  }
}

export interface RemoteModuleOptions {
  hyprland?: HyprlandInputProvider;
  wtype?: WtypeInputProvider;
  now?: () => number;
  ratePerSec?: number;
  rateBurst?: number;
}

function jsonResponse(body: unknown, status: number): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

/** Build a remote-input feature module with its own providers and rate limiter. */
export function createRemoteModule(options: RemoteModuleOptions = {}): FeatureModule {
  const hyprland = options.hyprland ?? new HyprlandInputProvider();
  const wtype = options.wtype ?? new WtypeInputProvider();
  const now = options.now ?? (() => Date.now());
  const limiter = new TokenBucket(
    options.ratePerSec ?? REMOTE_RATE_LIMIT_PER_SEC,
    options.rateBurst ?? REMOTE_RATE_BURST,
    now,
  );

  function capabilities(): RemoteCapabilities {
    return mergeCapabilities(hyprland.capabilities(), wtype.capabilities());
  }

  async function dispatchInput(input: RemoteInput): Promise<void> {
    switch (input.kind) {
      case "move":
        await hyprland.move(input);
        return;
      case "click":
        await hyprland.click(input.button);
        return;
      case "scroll":
        await hyprland.scroll(input.dx, input.dy);
        return;
      case "key":
        await wtype.key(input.key);
        return;
      case "text":
        await wtype.text(input.text);
        return;
    }
  }

  async function armHandler(ctx: FeatureContext): Promise<Response> {
    const raw = await ctx.readJson<unknown>(ARM_BODY_MAX_BYTES);
    if (!isRecord(raw)) throw new FeatureHttpError(400, "Body must be a JSON object");
    for (const field of Object.keys(raw)) {
      if (field !== "deviceId" && field !== "enabled") {
        throw new FeatureHttpError(400, `Unknown field: ${field}`);
      }
    }
    const { deviceId, enabled } = raw;
    if (typeof deviceId !== "string" || !DEVICE_ID_RE.test(deviceId)) {
      throw new FeatureHttpError(400, "deviceId is required");
    }
    if (typeof enabled !== "boolean") {
      throw new FeatureHttpError(400, "enabled must be a boolean");
    }
    if (enabled) {
      ctx.deviceState.armRemote(deviceId);
    } else {
      ctx.deviceState.disarmRemote(deviceId);
    }
    const armedAtMs = ctx.deviceState.get(deviceId)?.remoteArmedAtMs ?? null;
    return ctx.json({
      ok: true,
      deviceId,
      armed: enabled,
      armedAtMs,
      idleTimeoutMs: REMOTE_ARM_IDLE_MS,
      capabilities: capabilities(),
    });
  }

  const statusHandler = (ctx: FeatureContext): Response => {
    const deviceId = ctx.url.searchParams.get("deviceId");
    if (deviceId !== null && !DEVICE_ID_RE.test(deviceId)) {
      throw new FeatureHttpError(400, "Invalid deviceId");
    }
    if (deviceId) {
      const armed = ctx.deviceState.isRemoteArmed(deviceId);
      return ctx.json({
        deviceId,
        armed,
        armedAtMs: armed ? (ctx.deviceState.get(deviceId)?.remoteArmedAtMs ?? null) : null,
        idleTimeoutMs: REMOTE_ARM_IDLE_MS,
        capabilities: capabilities(),
      });
    }
    return ctx.json({
      deviceId: null,
      armed: false,
      armedAtMs: null,
      idleTimeoutMs: REMOTE_ARM_IDLE_MS,
      capabilities: capabilities(),
    });
  };

  const inputHandler = async (ctx: FeatureContext): Promise<Response> => {
    const device = ctx.device;
    if (!device) return ctx.json({ error: "Unauthorized" }, 401);
    if (ctx.contentLengthExceeds(REMOTE_INPUT_MAX_BYTES)) {
      throw new FeatureHttpError(413, "Request body too large");
    }
    if (!limiter.take(device.id)) {
      const res = jsonResponse({ error: "Rate limit exceeded" }, 429);
      res.headers.set("Retry-After", "1");
      return res;
    }
    if (!ctx.deviceState.isRemoteArmed(device.id)) {
      return ctx.json({ error: "Remote input is not armed" }, 409);
    }
    const raw = await ctx.readJson<unknown>(REMOTE_INPUT_MAX_BYTES);
    const parsed = parseRemoteInput(raw);
    if (!parsed.ok) throw new FeatureHttpError(400, parsed.error);
    try {
      await dispatchInput(parsed.input);
    } catch (e) {
      if (e instanceof RemoteProviderUnavailableError) {
        return ctx.json({ error: e.message, capabilities: capabilities() }, 503);
      }
      if (e instanceof RemoteProviderExecutionError) {
        return ctx.json({ error: e.message, capabilities: capabilities() }, 502);
      }
      throw e;
    }
    ctx.deviceState.noteRemoteInput(device.id);
    return new Response(null, { status: 204 });
  };

  const routes: FeatureRoute[] = [
    { method: "POST", path: "/api/remote/input", scope: "api", handler: inputHandler },
    { method: "POST", path: "/local/remote/arm", scope: "local", handler: armHandler },
    { method: "GET", path: "/local/remote/status", scope: "local", handler: statusHandler },
  ];

  return {
    id: "remote",
    capabilities: ["remote"],
    routes,
  };
}

export const remoteModule: FeatureModule = createRemoteModule();
