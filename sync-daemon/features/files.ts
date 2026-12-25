/**
 * File transfer feature for the notesmex sync daemon (KDE Connect-class).
 *
 * Phone -> PC: `POST /api/files?name=&mime=` streams the raw request body to
 * `incomingDir` (default ~/Downloads/notesmex), then emits `file.received`
 * to the desktop. PC -> phone: `POST /local/files?name=&mime=&deviceId=`
 * streams the body into `.notesmax-sync/outbox/<id>/<name>` and emits a
 * targeted `file.offer` (24 h expiry). The phone pulls with
 * `GET /api/files/:id` and confirms with `DELETE /api/files/:id`. The entry
 * is removed once the download completes, so the same id answers 404 after
 * download or expiry.
 */

import {
  closeSync,
  existsSync,
  lstatSync,
  mkdirSync,
  openSync,
  readdirSync,
  readFileSync,
  renameSync,
  rmSync,
  statSync,
  writeFileSync,
  writeSync,
} from "node:fs";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import { DESKTOP_IDENTITY } from "../events";
import type { FeatureContext, FeatureModule } from "./registry";

export const DEFAULT_MAX_FILE_BYTES = 512 * 1024 * 1024;
export const DEFAULT_OFFER_TTL_MS = 24 * 60 * 60 * 1000;
export const MAX_CONCURRENT_UPLOADS_PER_DEVICE = 4;
export const MAX_FILENAME_BYTES = 180;
export const DEFAULT_MIME = "application/octet-stream";

const NAME_QUERY_MAX_BYTES = 8 * 1024;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const MIME_RE = /^[a-z0-9][a-z0-9!#$&^_.+-]{0,126}\/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}$/;
const OUTBOX_META_NAME = ".meta.json";
const SWEEP_INTERVAL_MS = 10 * 60 * 1000;
const DOWNLOAD_CLEANUP_DELAY_MS = 60 * 1000;

function cleanupDelayMs(): number {
  const raw = process.env.NOTESMAX_FILE_CLEANUP_DELAY_MS;
  if (raw && /^\d+$/.test(raw.trim())) {
    const n = Number(raw.trim());
    if (Number.isSafeInteger(n) && n >= 0) return n;
  }
  return DOWNLOAD_CLEANUP_DELAY_MS;
}

export function maxFileBytes(): number {
  const raw = process.env.NOTESMAX_FILE_MAX_BYTES;
  if (raw && /^\d+$/.test(raw.trim())) {
    const n = Number(raw.trim());
    if (Number.isSafeInteger(n) && n > 0) return n;
  }
  return DEFAULT_MAX_FILE_BYTES;
}

export function offerTtlMs(): number {
  const raw = process.env.NOTESMAX_FILE_OFFER_TTL_MS;
  if (raw && /^\d+$/.test(raw.trim())) {
    const n = Number(raw.trim());
    if (Number.isSafeInteger(n) && n > 0) return n;
  }
  return DEFAULT_OFFER_TTL_MS;
}

function truncateUtf8(value: string, maxBytes: number): string {
  if (Buffer.byteLength(value, "utf8") <= maxBytes) return value;
  let out = "";
  let bytes = 0;
  for (const ch of value) {
    const n = Buffer.byteLength(ch, "utf8");
    if (bytes + n > maxBytes) break;
    out += ch;
    bytes += n;
  }
  return out;
}

/**
 * Name hygiene for both transfer directions. Strips directory parts, control
 * characters and leading dots, neutralises `..` and path separators, trims
 * trailing dots/spaces, and caps the UTF-8 length at 180 bytes.
 */
export function sanitizeFilename(raw: string): string {
  let name = String(raw ?? "");
  // Keep only the final path component (POSIX or Windows separators).
  name = name.split(/[\\/]/).filter((part) => part.length > 0).pop() ?? "";
  name = name.replace(/[\u0000-\u001f\u007f]/g, "");
  name = name.replace(/^[.\s]+/, "");
  name = name.replace(/\.{2,}/g, "_").replace(/[\\/]/g, "_");
  name = name.replace(/[.\s]+$/, "");
  if (Buffer.byteLength(name, "utf8") > MAX_FILENAME_BYTES) {
    // Keep a short extension intact when truncating the base name.
    const dot = name.lastIndexOf(".");
    let base = name;
    let ext = "";
    if (dot > 0) {
      const candidateExt = name.slice(dot);
      if (candidateExt.length > 1 && Buffer.byteLength(candidateExt, "utf8") <= 32) {
        ext = candidateExt;
        base = name.slice(0, dot);
      }
    }
    name = truncateUtf8(base, MAX_FILENAME_BYTES - Buffer.byteLength(ext, "utf8")) + ext;
  }
  name = name.replace(/[.\s]+$/, "");
  return name.length > 0 ? name : "file";
}

export function sanitizeMime(raw: string | null | undefined): string {
  const mime = String(raw ?? "").trim().toLowerCase();
  return MIME_RE.test(mime) ? mime : DEFAULT_MIME;
}

function uniqueName(dir: string, desired: string): { name: string; path: string } {
  const dot = desired.lastIndexOf(".");
  const base = dot > 0 ? desired.slice(0, dot) : desired;
  const ext = dot > 0 ? desired.slice(dot) : "";
  let candidate = desired;
  let counter = 1;
  while (existsSync(join(dir, candidate))) {
    counter += 1;
    const suffix = ` (${counter})`;
    const room = MAX_FILENAME_BYTES - Buffer.byteLength(suffix + ext, "utf8");
    const trimmedBase = truncateUtf8(base, Math.max(1, room));
    candidate = `${trimmedBase}${suffix}${ext}`;
  }
  return { name: candidate, path: join(dir, candidate) };
}

interface OutboxEntry {
  id: string;
  name: string;
  mime: string;
  size: number;
  deviceId: string;
  createdAtMs: number;
  expiresAtMs: number;
  dir: string;
  path: string;
}

interface FilesState {
  outbox: Map<string, OutboxEntry>;
  activeUploads: Map<string, number>;
  loaded: boolean;
  sweepTimer: ReturnType<typeof setInterval> | null;
}

const states = new Map<string, FilesState>();

function outboxRoot(metaDir: string): string {
  return join(metaDir, "outbox");
}

function loadOutbox(state: FilesState, metaDir: string): void {
  if (state.loaded) return;
  state.loaded = true;
  const root = outboxRoot(metaDir);
  let entries: string[] = [];
  try {
    entries = readdirSync(root);
  } catch {
    return;
  }
  for (const id of entries) {
    if (!UUID_RE.test(id)) continue;
    const dir = join(root, id);
    try {
      const metaRaw = readFileSync(join(dir, OUTBOX_META_NAME), "utf8");
      const meta = JSON.parse(metaRaw) as Partial<OutboxEntry>;
      if (typeof meta.name !== "string" || typeof meta.size !== "number") throw new Error("bad meta");
      const name = sanitizeFilename(meta.name);
      state.outbox.set(id, {
        id,
        name,
        mime: sanitizeMime(meta.mime),
        size: meta.size,
        deviceId: typeof meta.deviceId === "string" ? meta.deviceId : "",
        createdAtMs: typeof meta.createdAtMs === "number" ? meta.createdAtMs : 0,
        expiresAtMs: typeof meta.expiresAtMs === "number" ? meta.expiresAtMs : 0,
        dir,
        path: join(dir, name),
      });
    } catch {
      try {
        rmSync(dir, { recursive: true, force: true });
      } catch {
        // Best-effort cleanup of a corrupt outbox entry.
      }
    }
  }
}

function sweepOutbox(state: FilesState): void {
  const nowMs = Date.now();
  for (const [id, entry] of state.outbox) {
    if (entry.expiresAtMs <= nowMs || !existsSync(entry.path)) {
      state.outbox.delete(id);
      try {
        rmSync(entry.dir, { recursive: true, force: true });
      } catch {
        // Best-effort.
      }
    }
  }
}

function getState(metaDir: string): FilesState {
  let state = states.get(metaDir);
  if (!state) {
    state = { outbox: new Map(), activeUploads: new Map(), loaded: false, sweepTimer: null };
    states.set(metaDir, state);
  }
  loadOutbox(state, metaDir);
  sweepOutbox(state);
  return state;
}

function removeOutboxEntry(state: FilesState, entry: OutboxEntry): void {
  state.outbox.delete(entry.id);
  try {
    rmSync(entry.dir, { recursive: true, force: true });
  } catch {
    // Best-effort.
  }
}

/** Test helper: number of uploads currently streaming for a metaDir. */
export function activeUploadCount(metaDir: string, deviceId?: string): number {
  const state = states.get(metaDir);
  if (!state) return 0;
  if (deviceId !== undefined) return state.activeUploads.get(deviceId) ?? 0;
  let total = 0;
  for (const n of state.activeUploads.values()) total += n;
  return total;
}

function ensureIncomingDir(dir: string): void {
  let st;
  try {
    st = lstatSync(dir);
  } catch (e) {
    if ((e as { code?: string })?.code !== "ENOENT") throw e;
    mkdirSync(dir, { recursive: true, mode: 0o755 });
    st = lstatSync(dir);
  }
  if (st.isSymbolicLink()) {
    const err = new Error("incomingDir must not be a symlink") as Error & { status?: number };
    err.status = 409;
    throw err;
  }
  if (!st.isDirectory()) {
    const err = new Error("incomingDir is not a directory") as Error & { status?: number };
    err.status = 409;
    throw err;
  }
}

function errorResponse(ctx: FeatureContext, error: unknown): Response {
  const status = (error as { status?: number }).status;
  if (typeof status === "number" && status >= 400 && status < 600) {
    return ctx.json({ error: (error as Error).message || "Request failed" }, status);
  }
  throw error;
}

interface StreamOutcome {
  size: number;
}

/**
 * Stream `req.body` into `tmpPath`, enforcing `cap` bytes. Returns null when
 * the body exceeded the cap (the partial temp file is removed).
 */
async function streamBodyToFile(
  req: Request,
  tmpPath: string,
  cap: number,
): Promise<StreamOutcome | null> {
  const fd = openSync(tmpPath, "wx", 0o600);
  let size = 0;
  let exceeded = false;
  try {
    const body = req.body;
    if (body) {
      const reader = body.getReader();
      try {
        for (;;) {
          const { done, value } = await reader.read();
          if (done) break;
          if (!value || value.byteLength === 0) continue;
          size += value.byteLength;
          if (size > cap) {
            exceeded = true;
            try {
              await reader.cancel();
            } catch {
              // Ignore cancel errors.
            }
            break;
          }
          let offset = 0;
          while (offset < value.byteLength) {
            offset += writeSync(fd, value, offset, value.byteLength - offset);
          }
        }
      } finally {
        reader.releaseLock();
      }
    }
  } finally {
    closeSync(fd);
  }
  if (exceeded) {
    try {
      rmSync(tmpPath, { force: true });
    } catch {
      // Best-effort.
    }
    return null;
  }
  return { size };
}

function readPairedDeviceIds(metaDir: string): string[] {
  try {
    const raw = JSON.parse(readFileSync(join(metaDir, "devices.json"), "utf8")) as unknown;
    if (!Array.isArray(raw)) return [];
    return raw
      .map((d) => (d && typeof (d as { id?: unknown }).id === "string" ? (d as { id: string }).id : ""))
      .filter((id) => id.length > 0);
  } catch {
    return [];
  }
}

function fileNameFromQuery(ctx: FeatureContext): string {
  const raw = ctx.url.searchParams.get("name") ?? "";
  if (Buffer.byteLength(raw, "utf8") > NAME_QUERY_MAX_BYTES) {
    const err = new Error("File name too long") as Error & { status?: number };
    err.status = 400;
    throw err;
  }
  return sanitizeFilename(raw);
}

async function handlePhoneUpload(ctx: FeatureContext): Promise<Response> {
  const device = ctx.device;
  if (!device) return ctx.json({ error: "Unauthorized" }, 401);
  const state = getState(ctx.metaDir);
  const active = state.activeUploads.get(device.id) ?? 0;
  if (active >= MAX_CONCURRENT_UPLOADS_PER_DEVICE) {
    return ctx.json({ error: "Too many concurrent uploads" }, 429);
  }

  const cap = maxFileBytes();
  if (ctx.contentLengthExceeds(cap)) {
    return ctx.json({ error: "File exceeds size limit" }, 413);
  }

  let name: string;
  let mime: string;
  try {
    name = fileNameFromQuery(ctx);
    mime = sanitizeMime(ctx.url.searchParams.get("mime"));
  } catch (e) {
    return errorResponse(ctx, e);
  }

  try {
    ensureIncomingDir(ctx.incomingDir);
  } catch (e) {
    return errorResponse(ctx, e);
  }

  state.activeUploads.set(device.id, active + 1);
  const tmpPath = join(ctx.incomingDir, `.notesmex-upload-${randomUUID()}.part`);
  try {
    const outcome = await streamBodyToFile(ctx.req, tmpPath, cap);
    if (!outcome) return ctx.json({ error: "File exceeds size limit" }, 413);

    const destination = uniqueName(ctx.incomingDir, name);
    renameSync(tmpPath, destination.path);
    const id = randomUUID();
    const received = {
      id,
      name: destination.name,
      path: destination.path,
      size: outcome.size,
    };
    ctx.events.publish(device.id, "file.received", received, DESKTOP_IDENTITY);
    return ctx.json({ id, name: destination.name, size: outcome.size });
  } catch (e) {
    rmSync(tmpPath, { force: true });
    throw e;
  } finally {
    const current = state.activeUploads.get(device.id) ?? 1;
    if (current <= 1) state.activeUploads.delete(device.id);
    else state.activeUploads.set(device.id, current - 1);
  }
}

async function handleLocalOffer(ctx: FeatureContext): Promise<Response> {
  const cap = maxFileBytes();
  if (ctx.contentLengthExceeds(cap)) {
    return ctx.json({ error: "File exceeds size limit" }, 413);
  }

  let name: string;
  let mime: string;
  try {
    name = fileNameFromQuery(ctx);
    mime = sanitizeMime(ctx.url.searchParams.get("mime"));
  } catch (e) {
    return errorResponse(ctx, e);
  }

  const devices = readPairedDeviceIds(ctx.metaDir);
  const wanted = (ctx.url.searchParams.get("deviceId") ?? "").trim();
  let target: string;
  if (wanted) {
    if (!devices.includes(wanted)) return ctx.json({ error: "Unknown device" }, 404);
    target = wanted;
  } else if (devices.length === 1) {
    target = devices[0];
  } else if (devices.length === 0) {
    return ctx.json({ error: "No paired device" }, 409);
  } else {
    return ctx.json({ error: "deviceId is required" }, 400);
  }

  const state = getState(ctx.metaDir);
  const root = outboxRoot(ctx.metaDir);
  const id = randomUUID();
  const dir = join(root, id);
  const tmpPath = join(root, `.outbox-${id}.part`);
  mkdirSync(root, { recursive: true, mode: 0o700 });
  let moved = false;
  try {
    const outcome = await streamBodyToFile(ctx.req, tmpPath, cap);
    if (!outcome) return ctx.json({ error: "File exceeds size limit" }, 413);
    mkdirSync(dir, { recursive: true, mode: 0o700 });
    const finalPath = join(dir, name);
    renameSync(tmpPath, finalPath);
    moved = true;
    const nowMs = Date.now();
    const expiresAtMs = nowMs + offerTtlMs();
    const entry: OutboxEntry = {
      id,
      name,
      mime,
      size: outcome.size,
      deviceId: target,
      createdAtMs: nowMs,
      expiresAtMs,
      dir,
      path: finalPath,
    };
    const meta = {
      id: entry.id,
      name: entry.name,
      mime: entry.mime,
      size: entry.size,
      deviceId: entry.deviceId,
      createdAtMs: entry.createdAtMs,
      expiresAtMs: entry.expiresAtMs,
    };
    writeFileSync(join(dir, OUTBOX_META_NAME), JSON.stringify(meta), { mode: 0o600 });
    state.outbox.set(id, entry);
    const offer = { id, name, size: outcome.size, mime, expiresAtMs };
    ctx.events.publish(DESKTOP_IDENTITY, "file.offer", offer, target);
    return ctx.json({ ...offer, deviceId: target });
  } catch (e) {
    rmSync(tmpPath, { force: true });
    if (moved) rmSync(dir, { recursive: true, force: true });
    throw e;
  }
}

function encodeNameHeader(name: string): string {
  return /^[\x20-\x7e]+$/.test(name) && name.trim() === name ? name : encodeURIComponent(name);
}

function handleDownload(ctx: FeatureContext): Response {
  const id = ctx.params.id ?? "";
  if (!UUID_RE.test(id)) return ctx.json({ error: "File not found" }, 404);
  const state = getState(ctx.metaDir);
  const entry = state.outbox.get(id);
  if (!entry) return ctx.json({ error: "File not found" }, 404);
  // Only the device the file was offered to may download (or confirm) it.
  if (ctx.device && entry.deviceId && entry.deviceId !== ctx.device.id) {
    return ctx.json({ error: "File not found" }, 404);
  }
  if (entry.expiresAtMs <= Date.now()) {
    removeOutboxEntry(state, entry);
    return ctx.json({ error: "File not found" }, 404);
  }
  let size = entry.size;
  try {
    size = statSync(entry.path).size;
  } catch {
    removeOutboxEntry(state, entry);
    return ctx.json({ error: "File not found" }, 404);
  }

  // Hand the file to Bun as a Blob so the response carries Content-Length
  // even for large files; the entry is consumed now (any later GET is 404)
  // and its directory is removed after the response has had time to drain.
  state.outbox.delete(entry.id);
  const timer = setTimeout(() => {
    try {
      rmSync(entry.dir, { recursive: true, force: true });
    } catch {
      // Best-effort.
    }
  }, cleanupDelayMs());
  (timer as unknown as { unref?: () => void }).unref?.();

  const encodedName = encodeNameHeader(entry.name);
  return new Response(Bun.file(entry.path), {
    status: 200,
    headers: {
      "Content-Type": entry.mime,
      "Content-Length": String(size),
      "X-Notesmex-Name": encodedName,
      "Content-Disposition": `attachment; filename*=UTF-8''${encodeURIComponent(entry.name)}`,
      "Cache-Control": "no-store",
    },
  });
}

function handleDelete(ctx: FeatureContext): Response {
  const id = ctx.params.id ?? "";
  if (!UUID_RE.test(id)) return ctx.json({ error: "File not found" }, 404);
  const state = getState(ctx.metaDir);
  const entry = state.outbox.get(id);
  if (!entry) return ctx.json({ ok: true, removed: false });
  if (ctx.device && entry.deviceId && entry.deviceId !== ctx.device.id) {
    return ctx.json({ error: "File not found" }, 404);
  }
  removeOutboxEntry(state, entry);
  return ctx.json({ ok: true, removed: true });
}

export const filesModule: FeatureModule = {
  id: "files",
  capabilities: ["files"],
  routes: [
    { method: "GET", path: "/api/files/:id", scope: "api", handler: handleDownload },
    { method: "POST", path: "/api/files", scope: "api", handler: handlePhoneUpload },
    { method: "DELETE", path: "/api/files/:id", scope: "api", handler: handleDelete },
    { method: "POST", path: "/local/files", scope: "local", handler: handleLocalOffer },
  ],
  init({ metaDir }) {
    // A fresh daemon re-reads the outbox from disk (and sweeps stale entries).
    const previous = states.get(metaDir);
    if (previous?.sweepTimer) clearInterval(previous.sweepTimer);
    states.delete(metaDir);
    const state = getState(metaDir);
    state.sweepTimer = setInterval(() => {
      sweepOutbox(state);
    }, SWEEP_INTERVAL_MS);
    (state.sweepTimer as unknown as { unref?: () => void }).unref?.();
  },
};

