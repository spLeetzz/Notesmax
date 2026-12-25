import { createHash } from "node:crypto";
import { mkdirSync, readFileSync, readdirSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { hostname } from "node:os";
import { dirname } from "node:path";

export interface ClipboardPayload {
  kind: "text" | "image";
  mime: string;
  data: Uint8Array;
}

export interface ClipboardItem {
  kind: "text" | "image";
  mime: string;
  text?: string;
  dataBase64?: string;
  sha256: string;
  sourceDevice: string;
  updatedAtMs: number;
}

/**
 * Narrow pluggable seam for desktop clipboard backends.
 * Swap providers via NOTESMEX_CLIPBOARD_PROVIDER=auto|cliphist|wayland|memory
 * or implement this interface for any custom clipboard manager.
 */
export interface ClipboardProvider {
  readonly name: string;
  readLatest(): ClipboardPayload | null;
  write(payload: ClipboardPayload): void;
  stop?(): void;
}

const MAX_TEXT_BYTES = 512 * 1024;
const MAX_IMAGE_BYTES = 12 * 1024 * 1024;

/**
 * Persisted clips older than this are dropped (and unlinked) on load
 * (see ClipboardBridge.loadPersistedItem), and getLatest() stops
 * serving any clip older than this: clipboard.json / in-memory clips
 * must not resurrect indefinitely across restarts or long uptimes.
 */
export const CLIPBOARD_PERSIST_TTL_MS = 3600_000;

/**
 * Conservative at-rest secrecy heuristic for TEXT clips (defence in
 * depth only). Returns true for secret-shaped text:
 *  - a run of >= 32 chars from [A-Za-z0-9+/=_-] (token / base64 / hex /
 *    API-key shaped; charset+length is the proxy, no entropy scoring)
 *    anywhere in the trimmed text, or
 *  - "password" / "secret" / "token" / "api key" (case-insensitive
 *    substring; api-key written as `api[\s_-]?key`) within the first
 *    200 chars of the trimmed text.
 *
 * Limits: heuristics miss real secrets — short PINs/OTPs, prose
 * passwords, split/encoded/obfuscated or non-English-labelled secrets,
 * and anything in images. False positives are expected (long tokens,
 * hashes, IDs, docs mentioning a keyword early). This is NOT a
 * guarantee that an unflagged clip is safe.
 *
 * Gating is persistence-only: live in-memory sync and provider.write
 * are unaffected (callers still adopt/sync the clip); flagged text
 * clips just are not written to clipboard.json and so do not survive
 * a restart. A flagged text clip found in clipboard.json on load is
 * likewise dropped and unlinked (see loadPersistedItem).
 */
export function looksSensitiveText(text: string): boolean {
  if (!text) return false;
  const trimmed = text.trim();
  if (!trimmed) return false;
  if (/[A-Za-z0-9+/=_-]{32,}/.test(trimmed)) return true;
  return /(password|secret|token|api[\s_-]?key)/i.test(trimmed.slice(0, 200));
}

function sha256Buffer(buf: Uint8Array): string {
  return createHash("sha256").update(buf).digest("hex");
}

function detectImageMime(bytes: Uint8Array): string | null {
  if (bytes.length < 12) return null;
  // PNG: 89 50 4E 47 0D 0A 1A 0A
  if (bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) {
    return "image/png";
  }
  // JPEG: FF D8 FF
  if (bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return "image/jpeg";
  }
  // WebP: RIFF....WEBP
  if (
    bytes[0] === 0x52 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x46 &&
    bytes[8] === 0x57 &&
    bytes[9] === 0x45 &&
    bytes[10] === 0x42 &&
    bytes[11] === 0x50
  ) {
    return "image/webp";
  }
  return null;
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
      // runtime dir unavailable
    }
  }
  return env;
}

function commandExists(cmd: string): boolean {
  try {
    const res = Bun.spawnSync(["which", cmd], { stdout: "ignore", stderr: "ignore" });
    return res.exitCode === 0;
  } catch {
    return false;
  }
}

export class MemoryClipboardProvider implements ClipboardProvider {
  readonly name = "memory";
  private latest: ClipboardPayload | null = null;
  readLatest(): ClipboardPayload | null {
    return this.latest;
  }
  write(payload: ClipboardPayload): void {
    this.latest = payload;
  }
}

export class WaylandClipboardProvider implements ClipboardProvider {
  readonly name = "wayland";
  private wlCopyProc: ReturnType<typeof Bun.spawn> | null = null;

  readLatest(): ClipboardPayload | null {
    try {
      const env = buildWaylandEnv();
      if (!env.WAYLAND_DISPLAY) return null;

      const list = Bun.spawnSync(["wl-paste", "--list-types"], {
        env,
        stdout: "pipe",
        stderr: "ignore",
      });
      if (list.exitCode !== 0 || list.stdout.length === 0) return null;

      const types = Buffer.from(list.stdout)
        .toString("utf8")
        .split(/\r?\n/)
        .map((s) => s.trim())
        .filter(Boolean);

      const imageMime = types.find((t) => t === "image/png" || t === "image/jpeg" || t === "image/webp");
      if (imageMime) {
        const res = Bun.spawnSync(["wl-paste", "--type", imageMime], {
          env,
          stdout: "pipe",
          stderr: "ignore",
        });
        if (res.exitCode !== 0 || res.stdout.length === 0 || res.stdout.length > MAX_IMAGE_BYTES) return null;
        return { kind: "image", mime: imageMime, data: new Uint8Array(res.stdout) };
      }

      const textMime = types.find((t) => t === "text/plain;charset=utf-8" || t === "text/plain");
      if (textMime) {
        const res = Bun.spawnSync(["wl-paste", "--no-newline", "--type", textMime], {
          env,
          stdout: "pipe",
          stderr: "ignore",
        });
        if (res.exitCode !== 0 || res.stdout.length === 0 || res.stdout.length > MAX_TEXT_BYTES) return null;
        return { kind: "text", mime: "text/plain", data: new Uint8Array(res.stdout) };
      }
    } catch {
      // ignore transient Wayland errors
    }
    return null;
  }

  write(payload: ClipboardPayload): void {
    try {
      const env = buildWaylandEnv();
      if (!env.WAYLAND_DISPLAY) return;
      if (this.wlCopyProc) {
        try {
          this.wlCopyProc.kill();
        } catch {
          // ignore
        }
      }
      const mime = payload.kind === "text" ? "text/plain;charset=utf-8" : payload.mime;
      this.wlCopyProc = Bun.spawn(["wl-copy", "--type", mime], {
        env,
        stdin: payload.data,
        stdout: "ignore",
        stderr: "ignore",
      });
    } catch {
      // wl-copy unavailable
    }
  }

  stop(): void {
    if (this.wlCopyProc) {
      try {
        this.wlCopyProc.kill();
      } catch {
        // ignore
      }
      this.wlCopyProc = null;
    }
  }
}

/**
 * Integrates directly with cliphist (Super+V / caelestia clipboard):
 * - Reads the top cliphist entry cleanly (both text and binary images)
 * - Writes incoming phone items to the active Wayland clipboard only
 *   (wl-copy). Remote items are deliberately NOT stored into cliphist
 *   history: phone clips may contain secrets and cliphist persists them.
 *   If the user runs their own `wl-paste --watch cliphist store`, wl-copy
 *   may still trigger their watcher — that is their setup, not ours.
 */
export class CliphistClipboardProvider implements ClipboardProvider {
  readonly name = "cliphist";
  private readonly wayland = new WaylandClipboardProvider();
  private lastEntryHeader = "";

  readLatest(): ClipboardPayload | null {
    try {
      const env = buildWaylandEnv();
      const list = Bun.spawnSync(["cliphist", "list"], {
        env,
        stdout: "pipe",
        stderr: "ignore",
      });
      if (list.exitCode !== 0 || list.stdout.length === 0) {
        return this.wayland.readLatest();
      }
      const firstLine = Buffer.from(list.stdout).toString("utf8").split("\n")[0];
      if (!firstLine) return null;
      if (firstLine === this.lastEntryHeader) return null;

      const decoded = Bun.spawnSync(["cliphist", "decode"], {
        env,
        stdin: Buffer.from(firstLine, "utf8"),
        stdout: "pipe",
        stderr: "ignore",
      });
      if (decoded.exitCode !== 0 || decoded.stdout.length === 0) return null;
      this.lastEntryHeader = firstLine;

      const bytes = new Uint8Array(decoded.stdout);
      const imgMime = detectImageMime(bytes);
      if (imgMime) {
        if (bytes.length > MAX_IMAGE_BYTES) return null;
        return { kind: "image", mime: imgMime, data: bytes };
      }
      if (bytes.length > MAX_TEXT_BYTES) return null;
      return { kind: "text", mime: "text/plain", data: bytes };
    } catch {
      return this.wayland.readLatest();
    }
  }

  write(payload: ClipboardPayload): void {
    // Active Wayland clipboard only. Never persist remote-originated clips
    // into cliphist history (see class comment); readLatest() still picks
    // up locally-copied items via the user's own cliphist watcher, and the
    // bridge's lastKnownSha suppresses re-ingesting our own wl-copy writes
    // if that watcher does store them.
    this.wayland.write(payload);
  }

  stop(): void {
    this.wayland.stop();
  }
}

export function createClipboardProvider(mode?: string): ClipboardProvider {
  const chosen = (
    mode ||
    process.env.NOTESMEX_CLIPBOARD_PROVIDER ||
    process.env.NOTESMAX_CLIPBOARD_PROVIDER ||
    process.env.OMAWRITE_CLIPBOARD_PROVIDER ||
    "auto"
  ).toLowerCase();
  if (chosen === "memory") return new MemoryClipboardProvider();
  if (chosen === "wayland") return new WaylandClipboardProvider();
  if (chosen === "cliphist") return new CliphistClipboardProvider();
  if (commandExists("cliphist")) return new CliphistClipboardProvider();
  if (commandExists("wl-paste") && commandExists("wl-copy")) return new WaylandClipboardProvider();
  return new MemoryClipboardProvider();
}

export class ClipboardBridge {
  private current: ClipboardItem | null = null;
  private lastKnownSha = "";
  private pollTimer: ReturnType<typeof setInterval> | null = null;
  private expiryTimer: ReturnType<typeof setInterval> | null = null;
  private readonly provider: ClipboardProvider;
  private readonly hostLabel: string;
  private persistPath?: string;

  constructor(
    enableSystemClipboard: boolean,
    customProvider?: ClipboardProvider,
    persistPath?: string,
  ) {
    this.provider =
      customProvider ??
      (enableSystemClipboard ? createClipboardProvider() : new MemoryClipboardProvider());
    this.hostLabel = hostname();
    this.persistPath = persistPath;
    // Restore the latest item (if any) without calling provider.write:
    // loading must have no provider side effects. The existing startup
    // poll below is read-only and only replaces it if the system
    // clipboard has different content, via the usual pollOnce path.
    const persisted = this.loadPersistedItem();
    if (persisted) {
      this.current = persisted;
      this.lastKnownSha = persisted.sha256;
    }
    if (enableSystemClipboard && this.provider.name !== "memory") {
      this.pollOnce();
      this.pollTimer = setInterval(() => this.pollOnce(), 1200);
    }
    // While running, unlink the persisted clip once it passes the TTL
    // (instead of only on next load), so expired clips do not linger
    // at rest. Unref'd so it never keeps the process alive on its own.
    if (this.persistPath) {
      this.expiryTimer = setInterval(() => this.unlinkExpiredPersistedClip(), 1000);
      (this.expiryTimer as unknown as { unref?: () => void }).unref?.();
    }
  }

  /** Point persistence at a new path after the vault directory moved. */
  setPersistPath(persistPath?: string): void {
    this.persistPath = persistPath;
  }

  private unlinkExpiredPersistedClip(): void {
    if (!this.persistPath) return;
    try {
      let raw: string;
      try {
        raw = readFileSync(this.persistPath, "utf8");
      } catch {
        return;
      }
      let parsed: Partial<ClipboardItem>;
      try {
        parsed = JSON.parse(raw) as Partial<ClipboardItem>;
      } catch {
        return;
      }
      if (!parsed || typeof parsed !== "object") return;
      const updatedAtMs = parsed.updatedAtMs;
      // Missing/non-finite timestamps count as expired, matching
      // loadPersistedItem; otherwise expire strictly past the TTL.
      if (
        typeof updatedAtMs !== "number" ||
        !Number.isFinite(updatedAtMs) ||
        updatedAtMs < 0 ||
        Date.now() - updatedAtMs > CLIPBOARD_PERSIST_TTL_MS
      ) {
        rmSync(this.persistPath, { force: true });
      }
    } catch {
      // Best-effort expiry unlink.
    }
  }

  get providerName(): string {
    return this.provider.name;
  }

  getLatest(): ClipboardItem | null {
    if (!this.current) return null;
    // Expired in-memory clip: serve nothing, but deliberately keep
    // current/lastKnownSha intact. Clearing lastKnownSha could make
    // the next pollOnce() re-ingest the still-current system clipboard
    // copy in a loop; keeping state means pollOnce() adopts a genuinely
    // fresh/different system clip (new sha) with a fresh timestamp,
    // while this stale copy is simply no longer served.
    if (Date.now() - this.current.updatedAtMs > CLIPBOARD_PERSIST_TTL_MS) return null;
    return this.current;
  }

  private loadPersistedItem(): ClipboardItem | null {
    if (!this.persistPath) return null;
    const persistPath = this.persistPath;
    // Best-effort scrub of a persisted clip that must not be adopted
    // (expired, or sensitive text): unlink so it cannot linger on disk
    // or resurrect on a later restart.
    const dropPersistedFile = () => {
      try {
        rmSync(persistPath, { force: true });
      } catch {
        // Best-effort scrub.
      }
    };
    try {
      const parsed = JSON.parse(readFileSync(persistPath, "utf8")) as Partial<ClipboardItem>;
      if (!parsed || typeof parsed !== "object") return null;
      const nowMs = Date.now();
      // Missing/non-finite timestamps are expired, never fresh: a clip
      // file with no trustworthy age must not be adopted (or kept).
      if (
        typeof parsed.updatedAtMs !== "number" ||
        !Number.isFinite(parsed.updatedAtMs) ||
        parsed.updatedAtMs < 0
      ) {
        dropPersistedFile();
        return null;
      }
      const updatedAtMs = parsed.updatedAtMs;
      // Expired persisted clip: treat as no clip, adopt nothing, and
      // unlink the stale file best-effort rather than leaving it for a
      // later persistCurrent() to overwrite.
      if (nowMs - updatedAtMs > CLIPBOARD_PERSIST_TTL_MS) {
        dropPersistedFile();
        return null;
      }
      const sourceDevice =
        typeof parsed.sourceDevice === "string" ? parsed.sourceDevice : this.hostLabel;
      // The stored sha is restored as stored (and becomes lastKnownSha in
      // the constructor, preserving loop prevention); it is recomputed
      // only when absent/not a string.
      if (parsed.kind === "text") {
        if (typeof parsed.text !== "string") return null;
        const raw = Buffer.from(parsed.text, "utf8");
        if (raw.length === 0 || raw.length > MAX_TEXT_BYTES) return null;
        // Re-run the at-rest secrecy heuristic on load: a flagged text
        // clip in clipboard.json (legacy/tampered file — persistCurrent
        // never writes one) is dropped and unlinked, not adopted.
        if (looksSensitiveText(parsed.text)) {
          dropPersistedFile();
          return null;
        }
        return {
          kind: "text",
          mime:
            typeof parsed.mime === "string" && parsed.mime ? parsed.mime : "text/plain",
          text: parsed.text,
          sha256:
            typeof parsed.sha256 === "string" && parsed.sha256
              ? parsed.sha256
              : sha256Buffer(raw),
          sourceDevice,
          updatedAtMs,
        };
      }
      if (parsed.kind === "image") {
        if (typeof parsed.dataBase64 !== "string" || !parsed.dataBase64) return null;
        const raw = Buffer.from(parsed.dataBase64, "base64");
        if (raw.length === 0 || raw.length > MAX_IMAGE_BYTES) return null;
        return {
          kind: "image",
          mime:
            typeof parsed.mime === "string" && /^image\/[a-z0-9.+-]+$/i.test(parsed.mime)
              ? parsed.mime.toLowerCase()
              : "image/png",
          dataBase64: parsed.dataBase64,
          sha256:
            typeof parsed.sha256 === "string" && parsed.sha256
              ? parsed.sha256
              : sha256Buffer(raw),
          sourceDevice,
          updatedAtMs,
        };
      }
      return null;
    } catch {
      return null;
    }
  }

  private persistCurrent() {
    if (!this.persistPath || !this.current) return;
    // At-rest gate only (see looksSensitiveText): sensitive TEXT clips
    // still live-sync via this.current / provider.write in callers, but
    // are never written to clipboard.json. Images persist as before.
    if (
      this.current.kind === "text" &&
      typeof this.current.text === "string" &&
      looksSensitiveText(this.current.text)
    ) {
      // Also remove any earlier persisted clip: leaving it on disk would
      // resurrect that superseded clip on restart even though the current
      // (sensitive) clip is intentionally not persisted.
      try {
        rmSync(this.persistPath, { force: true });
      } catch {
        // Best-effort, matching the write path below.
      }
      return;
    }
    try {
      mkdirSync(dirname(this.persistPath), { recursive: true });
      const tmp = `${this.persistPath}.tmp-${process.pid}-${Date.now()}`;
      writeFileSync(tmp, JSON.stringify(this.current, null, 2) + "\n", { encoding: "utf8", mode: 0o600 });
      renameSync(tmp, this.persistPath);
    } catch {
      // Best-effort persistence, matching the history store.
    }
  }

  applyRemote(input: {
    kind: "text" | "image";
    mime?: string;
    text?: string;
    dataBase64?: string;
    sourceDevice?: string;
  }): ClipboardItem {
    const sourceDevice = (input.sourceDevice || "Android Phone").trim().slice(0, 64);
    if (input.kind === "image") {
      const b64 = (input.dataBase64 || "").trim();
      const raw = new Uint8Array(Buffer.from(b64, "base64"));
      if (raw.length === 0 || raw.length > MAX_IMAGE_BYTES) {
        throw new Error("Invalid or oversized image clipboard payload");
      }
      const mime =
        input.mime && /^image\/(png|jpeg|jpg|webp)$/i.test(input.mime)
          ? input.mime.toLowerCase()
          : "image/png";
      const sha256 = sha256Buffer(raw);
      const item: ClipboardItem = {
        kind: "image",
        mime,
        dataBase64: b64,
        sha256,
        sourceDevice,
        updatedAtMs: Date.now(),
      };
      this.current = item;
      this.lastKnownSha = sha256;
      this.persistCurrent();
      this.provider.write({ kind: "image", mime, data: raw });
      return item;
    }

    const text = input.text ?? "";
    const raw = new Uint8Array(Buffer.from(text, "utf8"));
    if (raw.length === 0 || raw.length > MAX_TEXT_BYTES) {
      throw new Error("Invalid or oversized text clipboard payload");
    }
    const sha256 = sha256Buffer(raw);
    const item: ClipboardItem = {
      kind: "text",
      mime: "text/plain",
      text,
      sha256,
      sourceDevice,
      updatedAtMs: Date.now(),
    };
    this.current = item;
    this.lastKnownSha = sha256;
    this.persistCurrent();
    this.provider.write({ kind: "text", mime: "text/plain", data: raw });
    return item;
  }

  stop() {
    if (this.pollTimer) {
      clearInterval(this.pollTimer);
      this.pollTimer = null;
    }
    if (this.expiryTimer) {
      clearInterval(this.expiryTimer);
      this.expiryTimer = null;
    }
    this.provider.stop?.();
  }

  private pollOnce() {
    const payload = this.provider.readLatest();
    if (!payload || payload.data.length === 0) return;
    const sha = sha256Buffer(payload.data);
    if (sha === this.lastKnownSha) return;
    this.lastKnownSha = sha;

    if (payload.kind === "image") {
      this.current = {
        kind: "image",
        mime: payload.mime,
        dataBase64: Buffer.from(payload.data).toString("base64"),
        sha256: sha,
        sourceDevice: this.hostLabel,
        updatedAtMs: Date.now(),
      };
      this.persistCurrent();
    } else {
      const text = Buffer.from(payload.data).toString("utf8");
      if (!text) return;
      this.current = {
        kind: "text",
        mime: "text/plain",
        text,
        sha256: sha,
        sourceDevice: this.hostLabel,
        updatedAtMs: Date.now(),
      };
      this.persistCurrent();
    }
  }
}
