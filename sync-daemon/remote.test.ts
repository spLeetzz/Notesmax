import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DeviceStateStore, REMOTE_ARM_IDLE_MS } from "./device-state";
import { EventHub } from "./events";
import {
  createRemoteModule,
  parseMonitorBounds,
  parseRemoteInput,
  REMOTE_INPUT_MAX_BYTES,
  TokenBucket,
  WtypeInputProvider,
  HyprlandInputProvider,
  type CommandRunner,
} from "./features/remote";
import {
  contentLengthExceeds,
  FeatureRegistry,
  readBytesBody,
  readJsonBody,
  readTextBody,
  type FeatureContextInput,
  type FeatureModule,
} from "./features/registry";
import { createSyncDaemon } from "./server";

let workDir = "";
let binDir = "";
let emptyBinDir = "";
let logFile = "";
let originalPath = "";
let daemon: ReturnType<typeof createSyncDaemon> | null = null;
let baseUrl = "";
let localAuth: Record<string, string> = {};

function writeFakeBin(name: string, body: string): void {
  const path = join(binDir, name);
  writeFileSync(path, body, { mode: 0o755 });
  chmodSync(path, 0o755);
}

function logLine(tool: string): string {
  return `{ printf '%s' "${tool}"; for a in "$@"; do printf '\\t%s' "$a"; done; printf '\\n'; } >> '${logFile}'`;
}

function installFakeTools(): void {
  writeFakeBin(
    "hyprctl",
    `#!/bin/sh
${logLine("hyprctl")}
if [ "$1" = "monitors" ]; then
  printf '%s\\n' '[{"name":"DP-1","focused":true,"x":0,"y":0,"width":1920,"height":1080},{"name":"HDMI-A-1","x":1920,"y":0,"width":1280,"height":720}]'
  exit 0
fi
if [ "$1" = "cursorpos" ]; then
  printf '%s\\n' "960,540"
  exit 0
fi
if [ "$1" = "dispatch" ]; then
  exit 0
fi
exit 1
`,
  );
  writeFakeBin(
    "ydotool",
    `#!/bin/sh
${logLine("ydotool")}
if [ "$FAKE_YDOTOOL_FAIL" = "1" ]; then
  echo "uinput permission denied" >&2
  exit 1
fi
exit 0
`,
  );
  writeFakeBin(
    "wtype",
    `#!/bin/sh
${logLine("wtype")}
exit 0
`,
  );
}

function readToolLog(): string[][] {
  if (!existsSync(logFile)) return [];
  const text = readFileSync(logFile, "utf8").trim();
  if (!text) return [];
  return text.split("\n").map((line) => line.split("\t"));
}

function clearToolLog(): void {
  writeFileSync(logFile, "", "utf8");
}

beforeEach(() => {
  originalPath = process.env.PATH ?? "";
  workDir = mkdtempSync(join(tmpdir(), "notesmax-remote-test-"));
  binDir = join(workDir, "bin");
  emptyBinDir = join(workDir, "empty-bin");
  logFile = join(workDir, "tool.log");
  mkdirSync(binDir, { recursive: true });
  mkdirSync(emptyBinDir, { recursive: true });
  writeFileSync(logFile, "", "utf8");
  installFakeTools();
  process.env.PATH = `${binDir}:${originalPath}`;
  delete process.env.FAKE_YDOTOOL_FAIL;

  writeFileSync(join(workDir, "notesmax.conf"), "[ai]\nenabled=false\n", "utf8");
  const vaultDir = join(workDir, "vault");
  daemon = createSyncDaemon({
    vaultDir,
    port: 0,
    host: "127.0.0.1",
    notesmaxConfPath: join(workDir, "notesmax.conf"),
    enableSystemClipboard: false,
    pcBatteryRoot: join(workDir, "power_supply"),
  });
  baseUrl = `http://127.0.0.1:${daemon.server.port}`;
  const token = readFileSync(join(vaultDir, ".notesmax-sync", "local-admin.token"), "utf8").trim();
  localAuth = { "x-notesmax-admin-token": token };
});

afterEach(() => {
  delete process.env.FAKE_YDOTOOL_FAIL;
  process.env.PATH = originalPath;
  daemon?.stop();
  daemon = null;
  if (workDir) rmSync(workDir, { recursive: true, force: true });
});

async function pairPhone(name = "Pixel 9") {
  const qrRes = await fetch(`${baseUrl}/local/pair-qr`, {
    method: "POST",
    headers: { "Content-Type": "application/json", ...localAuth },
  });
  const qr = (await qrRes.json()) as { payload: string };
  const pairToken = (JSON.parse(qr.payload) as { pairToken: string }).pairToken;
  const pairRes = await fetch(`${baseUrl}/api/pair`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ pairToken, deviceName: name }),
  });
  expect(pairRes.status).toBe(200);
  return (await pairRes.json()) as { deviceId: string; deviceToken: string };
}

function phoneAuth(deviceToken: string): Record<string, string> {
  return { Authorization: `Bearer ${deviceToken}`, "Content-Type": "application/json" };
}

async function armHttp(deviceId: string, enabled: boolean) {
  const res = await fetch(`${baseUrl}/local/remote/arm`, {
    method: "POST",
    headers: { "Content-Type": "application/json", ...localAuth },
    body: JSON.stringify({ deviceId, enabled }),
  });
  return { status: res.status, body: (await res.json()) as Record<string, unknown> };
}

async function sendInput(deviceToken: string, body: unknown): Promise<{ status: number; body: any }> {
  const res = await fetch(`${baseUrl}/api/remote/input`, {
    method: "POST",
    headers: phoneAuth(deviceToken),
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
  const text = await res.text();
  return { status: res.status, body: text ? JSON.parse(text) : null };
}

function ctxInput(req: Request, store: DeviceStateStore, deviceId?: string): FeatureContextInput {
  const url = new URL(req.url);
  return {
    req,
    url,
    scope: url.pathname.startsWith("/local/") ? "local" : "api",
    device: deviceId ? ({ id: deviceId } as FeatureContextInput["device"]) : undefined,
    clientIp: "127.0.0.1",
    events: new EventHub(),
    deviceState: store,
    clipboard: null as unknown as FeatureContextInput["clipboard"],
    metaDir: workDir,
    incomingDir: workDir,
    host: { name: "host", port: 1, urls: [] },
    json: (data: unknown, status = 200) =>
      new Response(JSON.stringify(data), {
        status,
        headers: { "Content-Type": "application/json" },
      }),
    readJson: <T,>(maxBytes?: number) => readJsonBody<T>(req, maxBytes),
    readText: (maxBytes?: number) => readTextBody(req, maxBytes),
    readBytes: (maxBytes?: number) => readBytesBody(req, maxBytes),
    contentLengthExceeds: (maxBytes: number) => contentLengthExceeds(req, maxBytes),
  };
}

function jsonReq(path: string, body: unknown): Request {
  return new Request(`http://127.0.0.1${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}

function recordingRunner(calls: string[][]): CommandRunner {
  return async (argv) => {
    calls.push([...argv]);
    if (argv[0] === "hyprctl" && argv[1] === "monitors") {
      return {
        code: 0,
        stdout: JSON.stringify([{ x: 0, y: 0, width: 1920, height: 1080 }]),
        stderr: "",
      };
    }
    if (argv[0] === "hyprctl" && argv[1] === "cursorpos") {
      return { code: 0, stdout: "960,540\n", stderr: "" };
    }
    return { code: 0, stdout: "", stderr: "" };
  };
}

function directSetup(options: { ratePerSec?: number; rateBurst?: number } = {}) {
  let nowMs = 1_000_000;
  const store = new DeviceStateStore({ now: () => nowMs, pcBatteryRoot: null });
  const calls: string[][] = [];
  const runner = recordingRunner(calls);
  const module: FeatureModule = createRemoteModule({
    hyprland: new HyprlandInputProvider({
      runner,
      env: { PATH: binDir },
      now: () => nowMs,
    }),
    wtype: new WtypeInputProvider({ runner, env: { PATH: binDir } }),
    now: () => nowMs,
    ratePerSec: options.ratePerSec ?? 1000,
    rateBurst: options.rateBurst ?? 1000,
  });
  const registry = new FeatureRegistry([module]);
  async function handle(method: string, path: string, body?: unknown) {
    const req =
      method === "GET"
        ? new Request(`http://127.0.0.1${path}`, { method: "GET" })
        : jsonReq(path, body ?? {});
    const url = new URL(req.url);
    return registry.handle(method, url.pathname, url.pathname.startsWith("/local/") ? "local" : "api", ctxInput(req, store, url.pathname.startsWith("/api/") ? "dev_a" : undefined));
  }
  return {
    store,
    calls,
    module,
    handle,
    advance(ms: number) {
      nowMs += ms;
    },
    get nowMs() {
      return nowMs;
    },
  };
}

describe("remote input validation", () => {
  test("parseRemoteInput accepts each kind and rejects bad shapes", () => {
    expect(parseRemoteInput({ kind: "move", x: 10.4, y: 20.6 })).toEqual({
      ok: true,
      input: { kind: "move", relative: false, x: 10, y: 21 },
    });
    expect(parseRemoteInput({ kind: "move", dx: -3, dy: 4 })).toEqual({
      ok: true,
      input: { kind: "move", relative: true, dx: -3, dy: 4 },
    });
    expect(parseRemoteInput({ kind: "click" })).toEqual({
      ok: true,
      input: { kind: "click", button: "left" },
    });
    expect(parseRemoteInput({ kind: "click", button: "middle" })).toEqual({
      ok: true,
      input: { kind: "click", button: "middle" },
    });
    expect(parseRemoteInput({ kind: "scroll", dy: 3 })).toEqual({
      ok: true,
      input: { kind: "scroll", dx: 0, dy: 3 },
    });
    expect(parseRemoteInput({ kind: "key", key: "Return" })).toEqual({
      ok: true,
      input: { kind: "key", key: "Return" },
    });
    expect(parseRemoteInput({ kind: "text", text: "hello" })).toEqual({
      ok: true,
      input: { kind: "text", text: "hello" },
    });

    const rejects: unknown[] = [
      null,
      [],
      "move",
      {},
      { kind: "exec", cmd: "rm" },
      { kind: "move" },
      { kind: "move", x: 1 },
      { kind: "move", x: 1, y: 2, dx: 3, dy: 4 },
      { kind: "move", x: -1, y: 2 },
      { kind: "move", dx: 1, dy: 2, extra: true },
      { kind: "move", dx: 1e9, dy: 0 },
      { kind: "move", dx: "1", dy: 2 },
      { kind: "click", button: "back" },
      { kind: "click", button: 0 },
      { kind: "scroll" },
      { kind: "scroll", dx: 0, dy: 0 },
      { kind: "scroll", dy: 60 },
      { kind: "key" },
      { kind: "key", key: "Return; rm -rf /" },
      { kind: "key", key: "-k" },
      { kind: "text" },
      { kind: "text", text: "" },
      { kind: "text", text: "-rf" },
      { kind: "text", text: "a\u0000b" },
      { kind: "text", text: "x", extra: 1 },
    ];
    for (const raw of rejects) {
      const parsed = parseRemoteInput(raw);
      expect(parsed.ok).toBe(false);
    }
  });

  test("parseMonitorBounds computes the bounding box and skips malformed monitors", () => {
    expect(parseMonitorBounds([])).toBeNull();
    expect(parseMonitorBounds(null)).toBeNull();
    expect(parseMonitorBounds([{ x: 0, y: 0, width: 0, height: 10 }])).toBeNull();
    expect(
      parseMonitorBounds([
        { x: 0, y: 0, width: 1920, height: 1080 },
        { x: 1920, y: 100, width: 1280, height: 720 },
        { bogus: true },
      ]),
    ).toEqual({ minX: 0, minY: 0, maxX: 3199, maxY: 1079 });
  });

  test("TokenBucket enforces burst then refills at the configured rate", () => {
    let nowMs = 0;
    const bucket = new TokenBucket(120, 60, () => nowMs);
    for (let i = 0; i < 60; i++) expect(bucket.take("dev_a")).toBe(true);
    expect(bucket.take("dev_a")).toBe(false);
    // Another device has its own bucket.
    expect(bucket.take("dev_b")).toBe(true);
    nowMs = 100;
    // 100 ms at 120/s = 12 tokens.
    for (let i = 0; i < 12; i++) expect(bucket.take("dev_a")).toBe(true);
    expect(bucket.take("dev_a")).toBe(false);
    nowMs = 10_000;
    for (let i = 0; i < 60; i++) expect(bucket.take("dev_a")).toBe(true);
    expect(bucket.take("dev_a")).toBe(false);
    bucket.reset();
    expect(bucket.take("dev_a")).toBe(true);
  });
});

describe("remote input routes with a controlled clock", () => {
  test("arm, disarm and 409 when not armed", async () => {
    const h = directSetup();
    const unarmed = await h.handle("POST", "/api/remote/input", { kind: "move", dx: 1, dy: 1 });
    expect(unarmed?.status).toBe(409);

    const armed = await h.handle("POST", "/local/remote/arm", { deviceId: "dev_a", enabled: true });
    expect(armed?.status).toBe(200);
    const armedBody = (await armed?.json()) as Record<string, any>;
    expect(armedBody.ok).toBe(true);
    expect(armedBody.armed).toBe(true);
    expect(armedBody.armedAtMs).toBe(1_000_000);
    expect(armedBody.idleTimeoutMs).toBe(REMOTE_ARM_IDLE_MS);
    expect(armedBody.capabilities).toEqual({
      pointer: true,
      clicks: true,
      scroll: true,
      keys: true,
      text: true,
    });

    const status = await h.handle("GET", "/local/remote/status?deviceId=dev_a");
    expect(status?.status).toBe(200);
    expect((await status?.json()) as Record<string, unknown>).toMatchObject({
      deviceId: "dev_a",
      armed: true,
      armedAtMs: 1_000_000,
    });

    const accepted = await h.handle("POST", "/api/remote/input", { kind: "move", x: 100, y: 100 });
    expect(accepted?.status).toBe(204);

    const off = await h.handle("POST", "/local/remote/arm", { deviceId: "dev_a", enabled: false });
    expect(off?.status).toBe(200);
    expect(((await off?.json()) as Record<string, unknown>).armed).toBe(false);
    const afterDisarm = await h.handle("POST", "/api/remote/input", { kind: "move", x: 100, y: 100 });
    expect(afterDisarm?.status).toBe(409);
  });

  test("arm route validates its body", async () => {
    const h = directSetup();
    const bad: unknown[] = [
      "not json",
      [],
      {},
      { deviceId: "", enabled: true },
      { deviceId: "bad id!", enabled: true },
      { deviceId: "dev_a", enabled: "yes" },
      { deviceId: "dev_a", enabled: true, extra: 1 },
    ];
    for (const body of bad) {
      const res = await h.handle("POST", "/local/remote/arm", body);
      expect(res?.status).toBe(400);
    }
    const badStatus = await h.handle("GET", "/local/remote/status?deviceId=bad%20id");
    expect(badStatus?.status).toBe(400);
    const plainStatus = await h.handle("GET", "/local/remote/status");
    expect(plainStatus?.status).toBe(200);
    expect(((await plainStatus?.json()) as Record<string, any>).armed).toBe(false);
  });

  test("auto-disarms after 120 s without input and refreshes on each accepted input", async () => {
    const h = directSetup();
    await h.handle("POST", "/local/remote/arm", { deviceId: "dev_a", enabled: true });
    h.advance(100_000);
    expect((await h.handle("POST", "/api/remote/input", { kind: "move", x: 5, y: 5 }))?.status).toBe(204);
    h.advance(REMOTE_ARM_IDLE_MS - 1);
    expect((await h.handle("POST", "/api/remote/input", { kind: "move", x: 5, y: 5 }))?.status).toBe(204);
    h.advance(REMOTE_ARM_IDLE_MS + 1);
    const expired = await h.handle("POST", "/api/remote/input", { kind: "move", x: 5, y: 5 });
    expect(expired?.status).toBe(409);
    expect(h.store.get("dev_a")?.remoteArmedAtMs).toBeNull();
    const status = await h.handle("GET", "/local/remote/status?deviceId=dev_a");
    expect(((await status?.json()) as Record<string, any>).armed).toBe(false);
  });

  test("rate limit returns 429 after burst and recovers with time", async () => {
    const h = directSetup({ ratePerSec: 10, rateBurst: 5 });
    await h.handle("POST", "/local/remote/arm", { deviceId: "dev_a", enabled: true });
    for (let i = 0; i < 5; i++) {
      expect((await h.handle("POST", "/api/remote/input", { kind: "move", x: 1, y: 1 }))?.status).toBe(204);
    }
    const limited = await h.handle("POST", "/api/remote/input", { kind: "move", x: 1, y: 1 });
    expect(limited?.status).toBe(429);
    expect(limited?.headers.get("Retry-After")).toBe("1");
    h.advance(100);
    expect((await h.handle("POST", "/api/remote/input", { kind: "move", x: 1, y: 1 }))?.status).toBe(204);
    expect((await h.handle("POST", "/api/remote/input", { kind: "move", x: 1, y: 1 }))?.status).toBe(429);
  });

  test("provider capabilities reflect missing tools and run commands as argv arrays", async () => {
    const calls: string[][] = [];
    const runner = recordingRunner(calls);
    const hyprland = new HyprlandInputProvider({ runner, env: { PATH: emptyBinDir } });
    const wtype = new WtypeInputProvider({ runner, env: { PATH: emptyBinDir } });
    expect(hyprland.capabilities()).toEqual({
      pointer: false,
      clicks: false,
      scroll: false,
      keys: false,
      text: false,
    });
    expect(wtype.capabilities()).toEqual({
      pointer: false,
      clicks: false,
      scroll: false,
      keys: false,
      text: false,
    });
    await expect(hyprland.move({ relative: false, x: 1, y: 1 })).rejects.toThrow("hyprctl");
    await expect(wtype.text("hello")).rejects.toThrow("wtype");
    expect(calls).toEqual([]);
  });
});

describe("remote input over HTTP with fake host tools", () => {
  test("requires bearer auth on input and admin token on arm/status", async () => {
    const paired = await pairPhone();
    expect((await fetch(`${baseUrl}/api/remote/input`, { method: "POST", body: "{}" })).status).toBe(401);
    expect(
      (
        await fetch(`${baseUrl}/api/remote/input`, {
          method: "POST",
          headers: { Authorization: "Bearer wrong", "Content-Type": "application/json" },
          body: JSON.stringify({ kind: "click" }),
        })
      ).status,
    ).toBe(401);
    expect(
      (
        await fetch(`${baseUrl}/local/remote/arm`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ deviceId: paired.deviceId, enabled: true }),
        })
      ).status,
    ).toBe(401);
    expect((await fetch(`${baseUrl}/local/remote/status`)).status).toBe(401);
  });

  test("arm/disarm lifecycle, provider capability flags, and 409 while disarmed", async () => {
    const paired = await pairPhone();
    const phone = paired.deviceToken;

    const beforeArm = await sendInput(phone, { kind: "click" });
    expect(beforeArm.status).toBe(409);

    const armed = await armHttp(paired.deviceId, true);
    expect(armed.status).toBe(200);
    expect(armed.body.armed).toBe(true);
    expect(typeof armed.body.armedAtMs).toBe("number");
    expect(armed.body.capabilities).toEqual({
      pointer: true,
      clicks: true,
      scroll: true,
      keys: true,
      text: true,
    });

    const statusRes = await fetch(`${baseUrl}/local/remote/status?deviceId=${paired.deviceId}`, {
      headers: localAuth,
    });
    expect(statusRes.status).toBe(200);
    expect(await statusRes.json()).toMatchObject({ deviceId: paired.deviceId, armed: true });

    // A second device's arming does not authorize this one.
    expect((await armHttp("other-device", true)).body.armed).toBe(true);
    const accepted = await sendInput(phone, { kind: "click" });
    expect(accepted.status).toBe(204);
    expect(accepted.body).toBeNull();

    const disarmed = await armHttp(paired.deviceId, false);
    expect(disarmed.status).toBe(200);
    expect(disarmed.body.armed).toBe(false);
    expect(disarmed.body.armedAtMs).toBeNull();
    expect((await sendInput(phone, { kind: "click" })).status).toBe(409);
  });

  test("move uses hyprctl geometry, relative cursor deltas, and clamps absolute moves", async () => {
    const paired = await pairPhone();
    await armHttp(paired.deviceId, true);

    const rel = await sendInput(paired.deviceToken, { kind: "move", dx: 10, dy: -5 });
    expect(rel.status).toBe(204);
    let log = readToolLog();
    expect(log[log.length - 1]).toEqual(["hyprctl", "dispatch", "movecursor", "970", "535"]);

    clearToolLog();
    const abs = await sendInput(paired.deviceToken, { kind: "move", x: 5000, y: 5000 });
    expect(abs.status).toBe(204);
    log = readToolLog();
    expect(log[log.length - 1]).toEqual(["hyprctl", "dispatch", "movecursor", "3199", "1079"]);

    clearToolLog();
    const bad = await sendInput(paired.deviceToken, { kind: "move", x: -5, y: 10 });
    expect(bad.status).toBe(400);
    expect(readToolLog()).toEqual([]);
  });

  test("clicks and scroll map to ydotool button and wheel codes", async () => {
    const paired = await pairPhone();
    await armHttp(paired.deviceId, true);
    clearToolLog();

    expect((await sendInput(paired.deviceToken, { kind: "click" })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "click", button: "right" })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "click", button: "middle" })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "click", button: "back" })).status).toBe(400);

    expect((await sendInput(paired.deviceToken, { kind: "scroll", dy: 2 })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "scroll", dy: -1 })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "scroll", dx: 1 })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "scroll", dx: -2, dy: 0 })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "scroll", dy: 51 })).status).toBe(400);

    const log = readToolLog();
    expect(log).toEqual([
      ["ydotool", "click", "0xC0"],
      ["ydotool", "click", "0xC1"],
      ["ydotool", "click", "0xC2"],
      ["ydotool", "click", "0x41"],
      ["ydotool", "click", "0x41"],
      ["ydotool", "click", "0x40"],
      ["ydotool", "click", "0x43"],
      ["ydotool", "click", "0x42"],
      ["ydotool", "click", "0x42"],
    ]);
  });

  test("keys and text go through wtype with argv only; text is one argument after --", async () => {
    const paired = await pairPhone();
    await armHttp(paired.deviceId, true);
    clearToolLog();

    expect((await sendInput(paired.deviceToken, { kind: "key", key: "Return" })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "key", key: "Return; rm -rf ~" })).status).toBe(400);
    const payload = "hello world; touch /tmp/pwned && $(whoami) `id`";
    expect((await sendInput(paired.deviceToken, { kind: "text", text: payload })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "text", text: "-rf /" })).status).toBe(400);
    expect((await sendInput(paired.deviceToken, { kind: "text", text: "" })).status).toBe(400);
    expect((await sendInput(paired.deviceToken, { kind: "text", text: "a\u0000b" })).status).toBe(400);

    expect(readToolLog()).toEqual([
      ["wtype", "-k", "Return"],
      ["wtype", "--", payload],
    ]);
  });

  test("caps the body at 4 KiB and rejects malformed JSON or unknown kinds", async () => {
    const paired = await pairPhone();
    await armHttp(paired.deviceId, true);

    const huge = await sendInput(paired.deviceToken, { kind: "text", text: "a".repeat(REMOTE_INPUT_MAX_BYTES) });
    expect(huge.status).toBe(413);
    const invalid = await sendInput(paired.deviceToken, "{not json");
    expect(invalid.status).toBe(400);
    const unknownKind = await sendInput(paired.deviceToken, { kind: "exec", cmd: ["sh", "-c", "id"] });
    expect(unknownKind.status).toBe(400);
    const extraField = await sendInput(paired.deviceToken, { kind: "move", dx: 1, dy: 1, extra: 1 });
    expect(extraField.status).toBe(400);
    const arrayBody = await sendInput(paired.deviceToken, [1, 2, 3]);
    expect(arrayBody.status).toBe(400);
    expect(readToolLog()).toEqual([]);
  });

  test("degrades gracefully when host tools are missing", async () => {
    const paired = await pairPhone();
    process.env.PATH = emptyBinDir;

    const armed = await armHttp(paired.deviceId, true);
    expect(armed.status).toBe(200);
    expect(armed.body.capabilities).toEqual({
      pointer: false,
      clicks: false,
      scroll: false,
      keys: false,
      text: false,
    });

    const move = await sendInput(paired.deviceToken, { kind: "move", dx: 1, dy: 1 });
    expect(move.status).toBe(503);
    expect(move.body.capabilities.pointer).toBe(false);
    const key = await sendInput(paired.deviceToken, { kind: "key", key: "Escape" });
    expect(key.status).toBe(503);
    const click = await sendInput(paired.deviceToken, { kind: "click" });
    expect(click.status).toBe(503);

    // Only wtype available: keyboard and text work, pointer reports unavailable.
    mkdirSync(join(emptyBinDir, "wtype-only"), { recursive: true });
    const wtypeOnly = join(emptyBinDir, "wtype-only");
    writeFileSync(join(wtypeOnly, "wtype"), readFileSync(join(binDir, "wtype")), { mode: 0o755 });
    chmodSync(join(wtypeOnly, "wtype"), 0o755);
    process.env.PATH = wtypeOnly;

    const statusRes = await fetch(`${baseUrl}/local/remote/status?deviceId=${paired.deviceId}`, {
      headers: localAuth,
    });
    expect(await statusRes.json()).toMatchObject({
      capabilities: { pointer: false, clicks: false, scroll: false, keys: true, text: true },
    });
    expect((await sendInput(paired.deviceToken, { kind: "move", dx: 1, dy: 1 })).status).toBe(503);
    expect((await sendInput(paired.deviceToken, { kind: "key", key: "Escape" })).status).toBe(204);
  });

  test("a ydotool failure hides clicks and scroll but leaves pointer and wtype working", async () => {
    const paired = await pairPhone();
    await armHttp(paired.deviceId, true);
    process.env.FAKE_YDOTOOL_FAIL = "1";

    const click = await sendInput(paired.deviceToken, { kind: "click" });
    expect(click.status).toBe(503);
    expect(click.body.capabilities.clicks).toBe(false);
    expect(click.body.capabilities.scroll).toBe(false);
    expect(click.body.capabilities.pointer).toBe(true);
    expect(click.body.capabilities.text).toBe(true);

    const statusRes = await fetch(`${baseUrl}/local/remote/status?deviceId=${paired.deviceId}`, {
      headers: localAuth,
    });
    const status = (await statusRes.json()) as { capabilities: Record<string, boolean> };
    expect(status.capabilities.clicks).toBe(false);
    expect(status.capabilities.scroll).toBe(false);

    expect((await sendInput(paired.deviceToken, { kind: "move", dx: 1, dy: 1 })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "text", text: "still works" })).status).toBe(204);
    expect((await sendInput(paired.deviceToken, { kind: "scroll", dy: 1 })).status).toBe(503);
  });

  test("a burst past 60 concurrent inputs yields 429s", async () => {
    const paired = await pairPhone();
    await armHttp(paired.deviceId, true);
    const burst = Array.from({ length: 150 }, () =>
      sendInput(paired.deviceToken, { kind: "move", dx: 1, dy: 1 }),
    );
    const results = await Promise.all(burst);
    const limited = results.filter((r) => r.status === 429).length;
    const accepted = results.filter((r) => r.status === 204).length;
    expect(limited).toBeGreaterThanOrEqual(1);
    expect(accepted + limited).toBe(150);
  });
});
