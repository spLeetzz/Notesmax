import { createHash } from "node:crypto";
import { readdirSync } from "node:fs";
import { hostname } from "node:os";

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
 * Swap providers via NOTESMAX_CLIPBOARD_PROVIDER=auto|cliphist|wayland|memory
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
 * - Writes incoming phone items to BOTH cliphist history AND active Wayland clipboard (wl-copy)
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
    // 1. Copy to active Wayland clipboard (which also triggers wl-paste --watch cliphist store)
    this.wayland.write(payload);
    // 2. Also ensure it is stored in cliphist even if a watcher isn't active yet
    try {
      const env = buildWaylandEnv();
      Bun.spawnSync(["cliphist", "store"], {
        env,
        stdin: payload.data,
        stdout: "ignore",
        stderr: "ignore",
      });
      const list = Bun.spawnSync(["cliphist", "list"], {
        env,
        stdout: "pipe",
        stderr: "ignore",
      });
      if (list.exitCode === 0 && list.stdout.length > 0) {
        this.lastEntryHeader = Buffer.from(list.stdout).toString("utf8").split("\n")[0] || "";
      }
    } catch {
      // ignore if cliphist temporarily busy
    }
  }

  stop(): void {
    this.wayland.stop();
  }
}

export function createClipboardProvider(mode?: string): ClipboardProvider {
  const chosen = (
    mode ||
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
  private readonly provider: ClipboardProvider;
  private readonly hostLabel: string;

  constructor(enableSystemClipboard: boolean, customProvider?: ClipboardProvider) {
    this.provider =
      customProvider ??
      (enableSystemClipboard ? createClipboardProvider() : new MemoryClipboardProvider());
    this.hostLabel = hostname();
    if (enableSystemClipboard && this.provider.name !== "memory") {
      this.pollOnce();
      this.pollTimer = setInterval(() => this.pollOnce(), 1200);
    }
  }

  get providerName(): string {
    return this.provider.name;
  }

  getLatest(): ClipboardItem | null {
    return this.current;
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
    this.provider.write({ kind: "text", mime: "text/plain", data: raw });
    return item;
  }

  stop() {
    if (this.pollTimer) {
      clearInterval(this.pollTimer);
      this.pollTimer = null;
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
    }
  }
}
