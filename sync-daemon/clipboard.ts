import { createHash } from "node:crypto";
import { readdirSync } from "node:fs";
import { hostname } from "node:os";

export interface ClipboardItem {
  kind: "text" | "image";
  mime: string;
  text?: string;
  dataBase64?: string;
  sha256: string;
  sourceDevice: string;
  updatedAtMs: number;
}

const MAX_TEXT_BYTES = 512 * 1024;
const MAX_IMAGE_BYTES = 12 * 1024 * 1024;

function sha256Buffer(buf: Uint8Array): string {
  return createHash("sha256").update(buf).digest("hex");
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

export class ClipboardBridge {
  private current: ClipboardItem | null = null;
  private lastKnownSha = "";
  private pollTimer: ReturnType<typeof setInterval> | null = null;
  private wlCopyProc: ReturnType<typeof Bun.spawn> | null = null;
  private readonly enableSystemClipboard: boolean;
  private readonly hostLabel: string;

  constructor(enableSystemClipboard: boolean) {
    this.enableSystemClipboard = enableSystemClipboard;
    this.hostLabel = hostname();
    if (enableSystemClipboard) {
      this.pollOnce();
      this.pollTimer = setInterval(() => this.pollOnce(), 1200);
    }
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
      const raw = Buffer.from(b64, "base64");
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
      if (this.enableSystemClipboard) {
        this.writeSystemClipboard(mime, raw);
      }
      return item;
    }

    const text = input.text ?? "";
    const raw = Buffer.from(text, "utf8");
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
    if (this.enableSystemClipboard) {
      this.writeSystemClipboard("text/plain;charset=utf-8", raw);
    }
    return item;
  }

  stop() {
    if (this.pollTimer) {
      clearInterval(this.pollTimer);
      this.pollTimer = null;
    }
    if (this.wlCopyProc) {
      try {
        this.wlCopyProc.kill();
      } catch {
        // ignore
      }
      this.wlCopyProc = null;
    }
  }

  private writeSystemClipboard(mime: string, data: Uint8Array) {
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
      // wl-copy stays alive in background to serve Wayland paste requests until overwritten.
      this.wlCopyProc = Bun.spawn(["wl-copy", "--type", mime], {
        env,
        stdin: data,
        stdout: "ignore",
        stderr: "ignore",
      });
    } catch {
      // wl-copy unavailable
    }
  }

  private pollOnce() {
    try {
      const env = buildWaylandEnv();
      if (!env.WAYLAND_DISPLAY) return;

      const list = Bun.spawnSync(["wl-paste", "--list-types"], {
        env,
        stdout: "pipe",
        stderr: "ignore",
      });
      if (list.exitCode !== 0 || list.stdout.length === 0) return;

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
        if (res.exitCode !== 0 || res.stdout.length === 0 || res.stdout.length > MAX_IMAGE_BYTES) return;
        const sha = sha256Buffer(res.stdout);
        if (sha === this.lastKnownSha) return;
        this.lastKnownSha = sha;
        this.current = {
          kind: "image",
          mime: imageMime,
          dataBase64: Buffer.from(res.stdout).toString("base64"),
          sha256: sha,
          sourceDevice: this.hostLabel,
          updatedAtMs: Date.now(),
        };
        return;
      }

      const textMime = types.find((t) => t === "text/plain;charset=utf-8" || t === "text/plain");
      if (textMime) {
        const res = Bun.spawnSync(["wl-paste", "--no-newline", "--type", textMime], {
          env,
          stdout: "pipe",
          stderr: "ignore",
        });
        if (res.exitCode !== 0 || res.stdout.length === 0 || res.stdout.length > MAX_TEXT_BYTES) return;
        const sha = sha256Buffer(res.stdout);
        if (sha === this.lastKnownSha) return;
        const text = Buffer.from(res.stdout).toString("utf8");
        if (!text) return;
        this.lastKnownSha = sha;
        this.current = {
          kind: "text",
          mime: "text/plain",
          text,
          sha256: sha,
          sourceDevice: this.hostLabel,
          updatedAtMs: Date.now(),
        };
      }
    } catch {
      // clipboard temporarily unavailable
    }
  }
}
