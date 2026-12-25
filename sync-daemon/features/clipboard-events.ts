import { readdirSync } from "node:fs";
import type { ClipboardBridge } from "../clipboard";
import { DESKTOP_IDENTITY, type EventHub } from "../events";
import type { FeatureContext, FeatureModule } from "./registry";

export const CLIPBOARD_HISTORY_DEFAULT_LIMIT = 5;
export const CLIPBOARD_HISTORY_MAX_LIMIT = 20;
export const CLIPBOARD_HISTORY_TEXT_MAX_BYTES = 8 * 1024;
export const CLIPBOARD_CHANGE_POLL_MS = 600;

const CLIPHIST_DECODE_MAX_BUFFER_BYTES = 256 * 1024;
const CLIPHIST_PREVIEW_MAX_CHARS = 200;
const BINARY_PREVIEW_PREFIX = "[[ binary data";

export interface CliphistResult {
  exitCode: number;
  stdout: Uint8Array;
}

/** Run `cliphist <args>`; null means the tool is missing or could not spawn. */
export type CliphistRunner = (args: string[], stdin?: string) => CliphistResult | null;

export interface ClipboardHistoryItem {
  id: string;
  kind: "text" | "image";
  preview: string;
  text?: string;
  bytes?: number;
}

export interface ClipboardHistory {
  available: boolean;
  items: ClipboardHistoryItem[];
}

function buildWaylandEnv(): Record<string, string> {
  const env: Record<string, string> = {};
  for (const [k, v] of Object.entries(process.env)) {
    if (v !== undefined) env[k] = v;
  }
  const runtimeDir = env.XDG_RUNTIME_DIR || `/run/user/${process.getuid?.() ?? 1000}`;
  env.XDG_RUNTIME_DIR = runtimeDir;
  if (!env.WAYLAND_DISPLAY) {
    try {
      const sock = readdirSync(runtimeDir).find((f) => /^wayland-\d+$/.test(f));
      if (sock) env.WAYLAND_DISPLAY = sock;
    } catch {
      // runtime dir unavailable; cliphist will fail and we degrade gracefully
    }
  }
  return env;
}

/** Spawn cliphist via argv (never a shell), returning null when unavailable. */
export function defaultCliphistRunner(args: string[], stdin?: string): CliphistResult | null {
  try {
    const res = Bun.spawnSync(["cliphist", ...args], {
      env: buildWaylandEnv(),
      stdin: stdin === undefined ? undefined : Buffer.from(stdin, "utf8"),
      stdout: "pipe",
      stderr: "ignore",
      maxBuffer: CLIPHIST_DECODE_MAX_BUFFER_BYTES,
    });
    return { exitCode: res.exitCode ?? 1, stdout: new Uint8Array(res.stdout) };
  } catch {
    return null;
  }
}

export function parseHistoryLimit(raw: string | null): number {
  if (raw === null) return CLIPBOARD_HISTORY_DEFAULT_LIMIT;
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return CLIPBOARD_HISTORY_DEFAULT_LIMIT;
  const n = Number(trimmed);
  if (!Number.isSafeInteger(n) || n < 1) return CLIPBOARD_HISTORY_DEFAULT_LIMIT;
  return Math.min(n, CLIPBOARD_HISTORY_MAX_LIMIT);
}

interface CliphistListLine {
  id: string;
  line: string;
  preview: string;
  kind: "text" | "image";
}

function parseCliphistLines(stdout: string, limit: number): CliphistListLine[] {
  const out: CliphistListLine[] = [];
  const lines = stdout.split(/\r?\n/);
  for (const rawLine of lines) {
    if (out.length >= limit) break;
    const line = rawLine.trim();
    if (!line) continue;
    const tab = line.indexOf("\t");
    const id = tab === -1 ? line : line.slice(0, tab);
    if (!/^\d+$/.test(id)) continue;
    const previewRaw = tab === -1 ? "" : line.slice(tab + 1);
    const preview = previewRaw.slice(0, CLIPHIST_PREVIEW_MAX_CHARS);
    out.push({
      id,
      line,
      preview,
      kind: preview.startsWith(BINARY_PREVIEW_PREFIX) ? "image" : "text",
    });
  }
  return out;
}

/**
 * Read the newest `limit` cliphist entries. Missing cliphist (or a failing
 * list) yields `{ available: false, items: [] }` so the desktop sheet can
 * show an empty state instead of an error. Text entries are decoded up to
 * 8 KiB; binary entries are described from the list preview only.
 */
export function readClipboardHistory(
  limit: number = CLIPBOARD_HISTORY_DEFAULT_LIMIT,
  run: CliphistRunner = defaultCliphistRunner,
): ClipboardHistory {
  const list = run(["list"]);
  if (!list || list.exitCode !== 0) return { available: false, items: [] };
  const stdout = new TextDecoder().decode(list.stdout);
  const entries = parseCliphistLines(stdout, limit);
  const items: ClipboardHistoryItem[] = [];
  for (const entry of entries) {
    const item: ClipboardHistoryItem = {
      id: entry.id,
      kind: entry.kind,
      preview: entry.preview,
    };
    if (entry.kind === "text") {
      const decoded = run(["decode"], entry.line);
      if (decoded && decoded.exitCode === 0 && decoded.stdout.length > 0) {
        item.bytes = decoded.stdout.length;
        const clipped =
          decoded.stdout.length > CLIPBOARD_HISTORY_TEXT_MAX_BYTES
            ? decoded.stdout.subarray(0, CLIPBOARD_HISTORY_TEXT_MAX_BYTES)
            : decoded.stdout;
        item.text = new TextDecoder().decode(clipped);
      }
    }
    items.push(item);
  }
  return { available: true, items };
}

function clipboardHistoryRoute(ctx: FeatureContext): Response {
  const limit = parseHistoryLimit(ctx.url.searchParams.get("limit"));
  const history = readClipboardHistory(limit);
  return ctx.json({ available: history.available, limit, items: history.items });
}

export interface ClipboardChangeSource {
  getLatest(): { sha256: string; kind: string } | null;
}

export interface WatchClipboardChangesOptions {
  events: EventHub;
  clipboard: ClipboardChangeSource;
  /** Paired device ids; the phone gets a targeted clipboard.changed event. */
  listDeviceIds: () => readonly string[];
  intervalMs?: number;
}

/**
 * Watch the desktop clipboard bridge and emit `clipboard.changed`
 * `{sha256, kind}` to every paired device whenever the current clip's sha
 * changes. Events already published by an existing route (e.g. the
 * `/local/clipboard` handler) are observed on the hub and not re-emitted.
 *
 * Wire once in server.ts after the hub + clipboard exist:
 *   watchClipboardChanges({ events: eventHub, clipboard, listDeviceIds: () => devices.map((d) => d.id) });
 */
export function watchClipboardChanges(options: WatchClipboardChangesOptions): () => void {
  const { events, clipboard, listDeviceIds } = options;
  const intervalMs = Math.max(100, options.intervalMs ?? CLIPBOARD_CHANGE_POLL_MS);
  let lastPublishedSha = clipboard.getLatest()?.sha256 ?? "";
  const unsubscribe = events.onEvent((event) => {
    if (event.type !== "clipboard.changed" || event.from !== DESKTOP_IDENTITY) return;
    const data = event.data as { sha256?: unknown } | null;
    if (data && typeof data.sha256 === "string" && data.sha256) {
      lastPublishedSha = data.sha256;
    }
  });
  const poll = () => {
    const latest = clipboard.getLatest();
    if (!latest || latest.sha256 === lastPublishedSha) return;
    lastPublishedSha = latest.sha256;
    const seen = new Set<string>();
    for (const deviceId of listDeviceIds()) {
      if (!deviceId || seen.has(deviceId)) continue;
      seen.add(deviceId);
      events.publish(
        DESKTOP_IDENTITY,
        "clipboard.changed",
        { sha256: latest.sha256, kind: latest.kind },
        deviceId,
      );
    }
  };
  const timer = setInterval(poll, intervalMs);
  (timer as unknown as { unref?: () => void }).unref?.();
  return () => {
    clearInterval(timer);
    unsubscribe();
  };
}

export const clipboardEventsModule: FeatureModule = {
  id: "clipboard-events",
  capabilities: ["clipboard"],
  routes: [
    {
      method: "GET",
      path: "/local/clipboard/history",
      scope: "local",
      handler: clipboardHistoryRoute,
    },
  ],
};
