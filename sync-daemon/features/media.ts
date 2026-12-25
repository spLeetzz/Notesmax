/**
 * Media control feature: phone <-> PC playback via `playerctl`.
 *
 * - Phone -> PC: `POST /api/media/command` runs `playerctl` with an argv
 *   array (never a shell). Missing `playerctl` degrades to a 503 and null
 *   PC media instead of failing.
 * - PC -> phone: `POST /local/media` publishes a targeted `media.command`
 *   event to the phone's event poll.
 * - PC media state: `playerctl metadata` is polled every 2 s only while a
 *   phone holds an open event poll, and cached in `deviceState.pcState()`.
 */

import { accessSync, constants, statSync } from "node:fs";
import { join } from "node:path";
import type { DeviceStateStore, MediaState } from "../device-state";
import { DESKTOP_IDENTITY, type EventHub } from "../events";
import { FeatureHttpError, type FeatureContext, type FeatureModule } from "./registry";

export const MEDIA_ACTIONS = ["playPause", "next", "prev", "stop"] as const;
export type MediaAction = (typeof MEDIA_ACTIONS)[number];

export const MEDIA_COMMAND_MAX_BYTES = 4 * 1024;
export const MEDIA_POLL_INTERVAL_MS = 2000;
export const PLAYERCTL_TIMEOUT_MS = 1500;
export const MAX_MEDIA_POSITION_MS = 7 * 24 * 60 * 60 * 1000;
export const DEFAULT_PLAYERCTL_BINARY = "playerctl";
/** Real tab characters: playerctl prints `\t` literally when given a backslash-t. */
export const PLAYERCTL_METADATA_FORMAT =
  "{{status}}\t{{title}}\t{{artist}}\t{{album}}\t{{position}}";

const PLAYERCTL_VERBS: Record<MediaAction, string> = {
  playPause: "play-pause",
  next: "next",
  prev: "previous",
  stop: "stop",
};

export interface MediaCommandPayload {
  action: MediaAction;
  positionMs?: number;
}

function parsePositiveNumber(raw: string | undefined): number | null {
  if (!raw) return null;
  const n = Number(raw.trim());
  return Number.isFinite(n) && n > 0 ? n : null;
}

function playerctlBinary(): string {
  const raw = process.env.NOTESMAX_PLAYERCTL;
  return raw && raw.trim() ? raw.trim() : DEFAULT_PLAYERCTL_BINARY;
}

function mediaPollIntervalMs(): number {
  const n = parsePositiveNumber(process.env.NOTESMAX_MEDIA_POLL_MS);
  if (n === null) return MEDIA_POLL_INTERVAL_MS;
  return Math.max(10, Math.floor(n));
}

/** Validate `{action, positionMs?}`; unknown fields are rejected. */
export function parseMediaCommand(raw: unknown): MediaCommandPayload | null {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const obj = raw as Record<string, unknown>;
  for (const key of Object.keys(obj)) {
    if (key !== "action" && key !== "positionMs") return null;
  }
  if (typeof obj.action !== "string") return null;
  if (!(MEDIA_ACTIONS as readonly string[]).includes(obj.action)) return null;
  let positionMs: number | undefined;
  if (obj.positionMs !== undefined && obj.positionMs !== null) {
    if (typeof obj.positionMs !== "number" || !Number.isFinite(obj.positionMs)) return null;
    if (obj.positionMs < 0 || obj.positionMs > MAX_MEDIA_POSITION_MS) return null;
    positionMs = Math.floor(obj.positionMs);
  }
  return positionMs === undefined ? { action: obj.action as MediaAction } : { action: obj.action as MediaAction, positionMs };
}

/** Argv lists (without the binary) for a media command; never a shell string. */
export function playerctlCommandArgv(action: MediaAction, positionMs?: number): string[][] {
  const argv: string[][] = [[PLAYERCTL_VERBS[action]]];
  if (positionMs !== undefined) {
    argv.push(["position", (positionMs / 1000).toFixed(3)]);
  }
  return argv;
}

/**
 * Parse one line of `playerctl metadata --format` output. Position arrives in
 * microseconds. A stopped/empty player with no metadata yields null.
 */
export function parsePlayerctlMetadata(stdout: string): MediaState | null {
  const line = stdout.split(/\r?\n/).find((l) => l.trim() !== "");
  if (!line) return null;
  const parts = line.split("\t");
  const status = (parts[0] ?? "").trim().toLowerCase();
  const title = (parts[1] ?? "").trim();
  const artist = (parts[2] ?? "").trim();
  const album = (parts[3] ?? "").trim();
  const positionRaw = (parts[4] ?? "").trim();
  if (!title && !artist && !album) {
    if (status === "playing" || status === "paused") {
      return { playing: status === "playing" };
    }
    return null;
  }
  const media: MediaState = {};
  if (title) media.title = title;
  if (artist) media.artist = artist;
  if (album) media.album = album;
  media.playing = status === "playing";
  if (positionRaw !== "") {
    const positionUs = Number(positionRaw);
    if (Number.isFinite(positionUs) && positionUs >= 0) media.positionMs = Math.floor(positionUs / 1000);
  }
  return media;
}

export interface PlayerctlRunResult {
  ok: boolean;
  missing: boolean;
  timedOut: boolean;
  exitCode: number | null;
  stdout: string;
  stderr: string;
}

export interface PlayerctlOptions {
  binary?: string;
  timeoutMs?: number;
}

function errorCode(error: unknown): string {
  const code = (error as { code?: unknown } | null)?.code;
  return typeof code === "string" ? code : "";
}

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function isMissingBinaryError(error: unknown): boolean {
  if (errorCode(error) === "ENOENT") return true;
  const message = errorMessage(error);
  return /ENOENT|Executable not found|No such file/i.test(message);
}

function isExecutableFile(path: string): boolean {
  try {
    if (!statSync(path).isFile()) return false;
    accessSync(path, constants.X_OK);
    return true;
  } catch {
    return false;
  }
}

/**
 * Resolve `binary` against the current PATH ourselves: Bun.spawn caches the
 * process-start PATH, so a runtime PATH change (tests, Settings) would
 * otherwise be ignored.
 */
export function resolveExecutable(binary: string): string | null {
  if (binary.includes("/")) return isExecutableFile(binary) ? binary : null;
  for (const dir of (process.env.PATH ?? "").split(":")) {
    if (!dir) continue;
    const candidate = join(dir, binary);
    if (isExecutableFile(candidate)) return candidate;
  }
  return null;
}

/** Run `playerctl <args>` as an argv array; a missing binary is not an error. */
export async function runPlayerctl(
  args: string[],
  options: PlayerctlOptions = {},
): Promise<PlayerctlRunResult> {
  const binary = options.binary ?? playerctlBinary();
  const timeoutMs = options.timeoutMs ?? PLAYERCTL_TIMEOUT_MS;
  const resolved = resolveExecutable(binary);
  if (!resolved) {
    return {
      ok: false,
      missing: true,
      timedOut: false,
      exitCode: null,
      stdout: "",
      stderr: `Executable not found: ${binary}`,
    };
  }
  let proc: ReturnType<typeof Bun.spawn>;
  try {
    // Pass the current env explicitly: Bun spawn otherwise snapshots the
    // environment from process start.
    proc = Bun.spawn([resolved, ...args], {
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
      env: { ...process.env },
    });
  } catch (error) {
    return {
      ok: false,
      missing: isMissingBinaryError(error),
      timedOut: false,
      exitCode: null,
      stdout: "",
      stderr: errorMessage(error),
    };
  }
  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    try {
      proc.kill();
    } catch {
      // Process already gone.
    }
  }, Math.max(1, timeoutMs));
  (timer as unknown as { unref?: () => void }).unref?.();
  try {
    const [stdout, stderr, exitCode] = await Promise.all([
      new Response(proc.stdout as ReadableStream<Uint8Array>).text(),
      new Response(proc.stderr as ReadableStream<Uint8Array>).text(),
      proc.exited,
    ]);
    return {
      ok: !timedOut && exitCode === 0,
      missing: false,
      timedOut,
      exitCode,
      stdout,
      stderr,
    };
  } catch (error) {
    return {
      ok: false,
      missing: isMissingBinaryError(error),
      timedOut,
      exitCode: null,
      stdout: "",
      stderr: errorMessage(error),
    };
  } finally {
    clearTimeout(timer);
  }
}

/** Current PC media state from playerctl, or null when unavailable/idle. */
export async function readPcMedia(options: PlayerctlOptions = {}): Promise<MediaState | null> {
  const result = await runPlayerctl(["metadata", "--format", PLAYERCTL_METADATA_FORMAT], options);
  if (!result.ok) return null;
  return parsePlayerctlMetadata(result.stdout);
}

export interface PcMediaCommandResult {
  ok: boolean;
  available: boolean;
  error?: string;
}

/** Execute a phone-requested media command on the PC via playerctl. */
export async function executePcMediaCommand(
  action: MediaAction,
  positionMs?: number,
  options: PlayerctlOptions = {},
): Promise<PcMediaCommandResult> {
  for (const argv of playerctlCommandArgv(action, positionMs)) {
    const result = await runPlayerctl(argv, options);
    if (result.missing) return { ok: false, available: false, error: "playerctl not available" };
    if (!result.ok) {
      const detail = result.stderr.trim().slice(0, 200);
      return {
        ok: false,
        available: true,
        error: result.timedOut ? "playerctl timed out" : detail || "playerctl failed",
      };
    }
  }
  return { ok: true, available: true };
}

export interface PcMediaPoller {
  readonly intervalMs: number;
  stop(): void;
  pollNow(): Promise<void>;
}

export interface PcMediaPollerOptions extends PlayerctlOptions {
  intervalMs?: number;
}

/**
 * Poll PC media with playerctl while at least one phone holds an open event
 * poll. When nobody is polling, polling stops and cached PC media clears.
 */
export function startPcMediaPoller(
  deviceState: DeviceStateStore,
  options: PcMediaPollerOptions = {},
): PcMediaPoller {
  const intervalMs = options.intervalMs ?? mediaPollIntervalMs();
  const playerctl: PlayerctlOptions = { binary: options.binary, timeoutMs: options.timeoutMs };
  let stopped = false;
  let inFlight: Promise<void> | null = null;

  const refresh = async (): Promise<void> => {
    if (!deviceState.anyDevicePolling()) {
      if (deviceState.pcState().media !== null) deviceState.setPcMedia(null);
      return;
    }
    if (inFlight) return inFlight;
    inFlight = (async () => {
      try {
        const media = await readPcMedia(playerctl);
        if (!stopped) deviceState.setPcMedia(media);
      } finally {
        inFlight = null;
      }
    })();
    return inFlight;
  };

  const timer = setInterval(() => {
    if (stopped) return;
    void refresh();
  }, intervalMs);
  (timer as unknown as { unref?: () => void }).unref?.();

  return {
    intervalMs,
    stop() {
      stopped = true;
      clearInterval(timer);
    },
    pollNow: refresh,
  };
}

const pollers = new WeakMap<EventHub, PcMediaPoller>();

async function refreshPcMediaNow(deviceState: DeviceStateStore): Promise<MediaState | null> {
  if (!deviceState.anyDevicePolling()) {
    deviceState.setPcMedia(null);
    return null;
  }
  const media = await readPcMedia();
  deviceState.setPcMedia(media);
  return media;
}

async function handlePhoneMediaCommand(ctx: FeatureContext): Promise<Response> {
  const raw = await ctx.readJson<unknown>(MEDIA_COMMAND_MAX_BYTES);
  const command = parseMediaCommand(raw);
  if (!command) throw new FeatureHttpError(400, "Invalid media command");
  const result = await executePcMediaCommand(command.action, command.positionMs);
  if (!result.ok) {
    if (!result.available) throw new FeatureHttpError(503, "playerctl not available");
    throw new FeatureHttpError(502, result.error || "playerctl failed");
  }
  const media = await refreshPcMediaNow(ctx.deviceState);
  return ctx.json({ ok: true, media });
}

async function handleLocalMedia(ctx: FeatureContext): Promise<Response> {
  const raw = await ctx.readJson<unknown>(MEDIA_COMMAND_MAX_BYTES);
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    throw new FeatureHttpError(400, "Invalid media command");
  }
  const obj = raw as Record<string, unknown>;
  for (const key of Object.keys(obj)) {
    if (key !== "deviceId" && key !== "action" && key !== "positionMs") {
      throw new FeatureHttpError(400, "Invalid media command");
    }
  }
  const deviceId = typeof obj.deviceId === "string" ? obj.deviceId.trim() : "";
  if (!deviceId || deviceId.length > 128) throw new FeatureHttpError(400, "Invalid deviceId");
  const command = parseMediaCommand({ action: obj.action, positionMs: obj.positionMs });
  if (!command) throw new FeatureHttpError(400, "Invalid media command");
  const data: Record<string, unknown> = { action: command.action };
  if (command.positionMs !== undefined) data.positionMs = command.positionMs;
  const event = ctx.events.publish(DESKTOP_IDENTITY, "media.command", data, deviceId);
  return ctx.json({ ok: true, seq: event.seq });
}

export const mediaModule: FeatureModule = {
  id: "media",
  capabilities: ["media"],
  routes: [
    {
      method: "POST",
      path: "/api/media/command",
      scope: "api",
      handler: handlePhoneMediaCommand,
    },
    {
      method: "POST",
      path: "/local/media",
      scope: "local",
      handler: handleLocalMedia,
    },
  ],
  init({ events, deviceState }) {
    pollers.get(events)?.stop();
    pollers.set(events, startPcMediaPoller(deviceState));
  },
};
