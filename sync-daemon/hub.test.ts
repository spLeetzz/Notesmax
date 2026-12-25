import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  DeviceStateStore,
  DEVICE_ONLINE_WINDOW_MS,
  normalizeBatteryState,
  normalizeMediaState,
  readPcBattery,
  REMOTE_ARM_IDLE_MS,
} from "./device-state";
import {
  DESKTOP_IDENTITY,
  EVENT_RING_CAPACITY,
  EVENT_TTL_MS,
  EventHub,
  parseEventPollQuery,
} from "./events";
import { featureModules } from "./features/index";
import {
  FeatureHttpError,
  FeatureRegistry,
  readJsonBody,
  readTextBody,
  type FeatureModule,
  type FeatureRoute,
} from "./features/registry";
import { createSyncDaemon } from "./server";

let workDir = "";
let daemon: ReturnType<typeof createSyncDaemon> | null = null;
let baseUrl = "";
let localAuth: Record<string, string> = {};

function setupDaemon(extra: { pcBatteryRoot?: string | null } = {}) {
  const vaultDir = join(workDir, "vault");
  daemon = createSyncDaemon({
    vaultDir,
    port: 0,
    host: "127.0.0.1",
    notesmaxConfPath: join(workDir, "notesmax.conf"),
    enableSystemClipboard: false,
    pcBatteryRoot: extra.pcBatteryRoot ?? join(workDir, "power_supply"),
  });
  baseUrl = `http://127.0.0.1:${daemon.server.port}`;
  const token = readFileSync(join(vaultDir, ".notesmax-sync", "local-admin.token"), "utf8").trim();
  localAuth = { "x-notesmax-admin-token": token };
}

beforeEach(() => {
  workDir = mkdtempSync(join(tmpdir(), "notesmax-hub-test-"));
  writeFileSync(join(workDir, "notesmax.conf"), "[ai]\nenabled=false\n", "utf8");
  const batDir = join(workDir, "power_supply", "BAT0");
  mkdirSync(batDir, { recursive: true });
  writeFileSync(join(batDir, "capacity"), "86\n", "utf8");
  writeFileSync(join(batDir, "status"), "Charging\n", "utf8");
  setupDaemon();
});

afterEach(() => {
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
  return (await pairRes.json()) as {
    deviceId: string;
    deviceToken: string;
    capabilities: string[];
  };
}

function phoneAuth(deviceToken: string): Record<string, string> {
  return { Authorization: `Bearer ${deviceToken}`, "Content-Type": "application/json" };
}

describe("EventHub", () => {
  test("assigns monotonic seq from 1 and stamps envelope fields", () => {
    let nowMs = 1_000;
    const hub = new EventHub({ now: () => nowMs });
    const first = hub.publish("dev_a", "battery", { level: 50, charging: false });
    nowMs = 2_000;
    const second = hub.publish(DESKTOP_IDENTITY, "ping", {}, "dev_a");
    expect(first).toEqual({
      seq: 1,
      tsMs: 1_000,
      from: "dev_a",
      to: DESKTOP_IDENTITY,
      type: "battery",
      data: { level: 50, charging: false },
    });
    expect(second.seq).toBe(2);
    expect(second.to).toBe("dev_a");
    expect(hub.latestSeq).toBe(2);
  });

  test("ring keeps the newest 256 events and reports resync for evicted cursors", () => {
    const hub = new EventHub();
    for (let i = 0; i < 300; i++) hub.publish("dev_a", "tick", { i });
    expect(hub.size).toBe(EVENT_RING_CAPACITY);
    const gap = hub.snapshot(0, DESKTOP_IDENTITY);
    expect(gap.resync).toBe(true);
    expect(gap.events.length).toBe(EVENT_RING_CAPACITY);
    expect(gap.events[0].seq).toBe(45);
    expect(gap.events[EVENT_RING_CAPACITY - 1].seq).toBe(300);
    expect(gap.cursor).toBe(300);
    // Cursor exactly at the last evicted seq still continues without resync.
    const atEdge = hub.snapshot(44, DESKTOP_IDENTITY);
    expect(atEdge.resync).toBe(false);
    expect(atEdge.events.length).toBe(EVENT_RING_CAPACITY);
    // Cursor inside the retained window returns only newer events.
    const tail = hub.snapshot(298, DESKTOP_IDENTITY);
    expect(tail.resync).toBe(false);
    expect(tail.events.map((e) => e.seq)).toEqual([299, 300]);
  });

  test("TTL expires events after ten minutes and prunes on access", () => {
    let nowMs = 10_000;
    const hub = new EventHub({ now: () => nowMs });
    hub.publish("dev_a", "old", {});
    nowMs += EVENT_TTL_MS + 1;
    const expired = hub.snapshot(0, DESKTOP_IDENTITY);
    expect(expired.events).toEqual([]);
    expect(expired.resync).toBe(true);
    expect(expired.cursor).toBe(1);
    hub.publish("dev_a", "fresh", {});
    // A cursor that already saw the expired event continues without resync.
    const after = hub.snapshot(1, DESKTOP_IDENTITY);
    expect(after.events.map((e) => e.type)).toEqual(["fresh"]);
    expect(after.resync).toBe(false);
    // A cursor older than the expired event was given a fresh start.
    expect(hub.snapshot(0, DESKTOP_IDENTITY).resync).toBe(true);
  });

  test("targeted delivery only wakes the addressed identity", async () => {
    const hub = new EventHub();
    const desktopWait = hub.wait(0, DESKTOP_IDENTITY, 5_000);
    const phoneWait = hub.wait(0, "dev_a", 5_000);
    setTimeout(() => hub.publish(DESKTOP_IDENTITY, "ping", {}, "dev_a"), 5);
    const phone = await phoneWait;
    expect(phone.events.map((e) => e.type)).toEqual(["ping"]);
    expect(phone.resync).toBe(false);
    // The desktop waiter is still pending; an untargeted publish resolves it.
    hub.publish("dev_a", "battery", { level: 10 });
    const desktop = await desktopWait;
    expect(desktop.events.map((e) => e.type)).toEqual(["battery"]);
    expect(desktop.events[0].from).toBe("dev_a");
  });

  test("long-poll times out with an empty result and current cursor", async () => {
    const hub = new EventHub();
    hub.publish("dev_a", "battery", { level: 10 });
    const started = Date.now();
    const result = await hub.wait(1, DESKTOP_IDENTITY, 40);
    expect(Date.now() - started).toBeGreaterThanOrEqual(25);
    expect(result).toEqual({ events: [], cursor: 1, resync: false });
  });

  test("cursor ahead of the sequence (daemon restart) triggers resync", () => {
    const hub = new EventHub();
    hub.publish("dev_a", "battery", { level: 10 });
    const restarted = hub.snapshot(9, DESKTOP_IDENTITY);
    expect(restarted.resync).toBe(true);
    expect(restarted.cursor).toBe(1);
    expect(restarted.events.map((e) => e.seq)).toEqual([1]);
  });

  test("a fifth concurrent poll for one identity evicts the oldest with conflict", async () => {
    const hub = new EventHub();
    const waits = [0, 1, 2, 3].map(() => hub.wait(0, DESKTOP_IDENTITY, 5_000));
    await Promise.resolve();
    const fifth = hub.wait(0, DESKTOP_IDENTITY, 30);
    const first = await waits[0];
    expect(first.conflict).toBe(true);
    // A different identity is unaffected by the desktop's limit.
    const phone = await hub.wait(0, "dev_b", 20);
    expect(phone.conflict).toBeUndefined();
    hub.closeAll();
    const remaining = await Promise.all(waits.slice(1));
    expect(remaining.every((r) => r.closed === true)).toBe(true);
    expect((await fifth).closed).toBe(true);
  });

  test("closeAll resolves pending waits with closed and rejects new waits", async () => {
    const hub = new EventHub();
    const pending = hub.wait(0, DESKTOP_IDENTITY, 5_000);
    hub.closeAll();
    expect(await pending).toEqual({ events: [], cursor: 0, resync: false, closed: true });
    expect((await hub.wait(0, DESKTOP_IDENTITY, 10)).closed).toBe(true);
  });

  test("onEvent listeners observe every publish and can unsubscribe", () => {
    const hub = new EventHub();
    const seen: string[] = [];
    const off = hub.onEvent((event) => seen.push(`${event.type}:${event.to}`));
    hub.publish("dev_a", "battery", {});
    hub.publish(DESKTOP_IDENTITY, "ping", {}, "dev_a");
    off();
    hub.publish("dev_a", "share.text", {});
    expect(seen).toEqual(["battery:desktop", "ping:dev_a"]);
  });

  test("parseEventPollQuery validates since/timeout and clamps timeout", () => {
    expect(parseEventPollQuery(new URL("http://x/local/events"))).toEqual({
      ok: true,
      since: 0,
      timeoutMs: 25_000,
    });
    expect(parseEventPollQuery(new URL("http://x/local/events?since=12&timeout=500"))).toEqual({
      ok: true,
      since: 12,
      timeoutMs: 500,
    });
    expect(parseEventPollQuery(new URL("http://x/local/events?timeout=999999")).timeoutMs).toBe(30_000);
    expect(parseEventPollQuery(new URL("http://x/local/events?since=-1")).ok).toBe(false);
    expect(parseEventPollQuery(new URL("http://x/local/events?since=abc")).ok).toBe(false);
    expect(parseEventPollQuery(new URL("http://x/local/events?timeout=1.5")).ok).toBe(false);
  });
});

describe("DeviceStateStore", () => {
  test("online comes from an open poll or a last-seen within 15 s", () => {
    let nowMs = 100_000;
    const store = new DeviceStateStore({ now: () => nowMs, pcBatteryRoot: null });
    expect(store.isOnline("dev_a")).toBe(false);
    store.touch("dev_a");
    expect(store.isOnline("dev_a")).toBe(true);
    nowMs += DEVICE_ONLINE_WINDOW_MS;
    expect(store.isOnline("dev_a")).toBe(true);
    nowMs += 1;
    expect(store.isOnline("dev_a")).toBe(false);
    store.openPoll("dev_a");
    expect(store.isOnline("dev_a")).toBe(true);
    expect(store.openPolls("dev_a")).toBe(1);
    expect(store.anyDevicePolling()).toBe(true);
    // An open poll stays online even past the last-seen window.
    nowMs += 600_000;
    expect(store.isOnline("dev_a")).toBe(true);
    store.closePoll("dev_a");
    expect(store.openPolls("dev_a")).toBe(0);
    expect(store.isOnline("dev_a")).toBe(false);
    expect(store.anyDevicePolling()).toBe(false);
  });

  test("battery, media, notification count and device removal", () => {
    const store = new DeviceStateStore({ now: () => 1_000, pcBatteryRoot: null });
    store.touch("dev_a");
    store.setBattery("dev_a", { level: 72, charging: true });
    store.setMedia("dev_a", { title: "Song", playing: true });
    store.adjustNotificationCount("dev_a", 2);
    store.adjustNotificationCount("dev_a", -5);
    const state = store.get("dev_a");
    expect(state?.battery).toEqual({ level: 72, charging: true });
    expect(state?.media).toEqual({ title: "Song", playing: true });
    expect(state?.notificationCount).toBe(0);
    store.setNotificationCount("dev_a", 3);
    expect(store.get("dev_a")?.notificationCount).toBe(3);
    store.remove("dev_a");
    expect(store.get("dev_a")).toBeUndefined();
    store.touch("dev_b");
    store.clear();
    expect(store.get("dev_b")).toBeUndefined();
  });

  test("remote arm expires after 120 s idle and input refreshes it", () => {
    let nowMs = 50_000;
    const store = new DeviceStateStore({ now: () => nowMs, pcBatteryRoot: null });
    expect(store.isRemoteArmed("dev_a")).toBe(false);
    store.armRemote("dev_a");
    expect(store.isRemoteArmed("dev_a")).toBe(true);
    nowMs += REMOTE_ARM_IDLE_MS;
    store.noteRemoteInput("dev_a");
    expect(store.isRemoteArmed("dev_a")).toBe(true);
    nowMs += REMOTE_ARM_IDLE_MS + 1;
    expect(store.isRemoteArmed("dev_a")).toBe(false);
    expect(store.get("dev_a")?.remoteArmedAtMs).toBeNull();
    store.armRemote("dev_a");
    store.disarmRemote("dev_a");
    expect(store.isRemoteArmed("dev_a")).toBe(false);
  });

  test("PC battery is read from a sysfs fixture root and cached until it ages", () => {
    const root = join(workDir, "power_supply");
    expect(readPcBattery(root)).toEqual({ level: 86, charging: true });
    expect(readPcBattery(join(workDir, "missing-root"))).toBeNull();
    let nowMs = 1_000;
    const store = new DeviceStateStore({ now: () => nowMs, pcBatteryRoot: root });
    expect(store.pcState().battery).toEqual({ level: 86, charging: true });
    expect(store.pcState().media).toBeNull();
    writeFileSync(join(root, "BAT0", "capacity"), "40\n", "utf8");
    writeFileSync(join(root, "BAT0", "status"), "Discharging\n", "utf8");
    // Within the cache window the old reading is served.
    expect(store.pcState().battery?.level).toBe(86);
    nowMs += 6_000;
    expect(store.pcState().battery).toEqual({ level: 40, charging: false });
    store.setPcMedia({ title: "Track", playing: true });
    expect(store.pcState().media).toEqual({ title: "Track", playing: true });
    const disabled = new DeviceStateStore({ pcBatteryRoot: null });
    expect(disabled.pcState().battery).toBeNull();
  });

  test("payload normalizers reject malformed battery and filter media fields", () => {
    expect(normalizeBatteryState({ level: 72, charging: true })).toEqual({ level: 72, charging: true });
    expect(normalizeBatteryState({ level: 150 })).toBeNull();
    expect(normalizeBatteryState({ level: "72" })).toBeNull();
    expect(normalizeBatteryState({ level: 50, charging: "yes" })).toBeNull();
    expect(normalizeBatteryState(null)).toBeNull();
    expect(
      normalizeMediaState({
        title: "Song",
        artist: "Artist",
        playing: false,
        positionMs: 12.7,
        canNext: true,
        evil: "drop-me",
      }),
    ).toEqual({ title: "Song", artist: "Artist", playing: false, positionMs: 12, canNext: true });
    expect(normalizeMediaState([])).toBeNull();
  });
});

describe("FeatureRegistry", () => {
  test("registered foundation stubs expose stable ids and capabilities in order", () => {
    expect(featureModules.map((m) => m.id)).toEqual([
      "clipboard-events",
      "files",
      "notifications",
      "media",
      "remote",
      "share",
      "presence",
      "commands",
    ]);
    expect(new FeatureRegistry(featureModules).capabilities()).toEqual([
      "clipboard",
      "files",
      "notifications",
      "media",
      "remote",
      "share",
      "ping",
      "battery",
      "commands",
    ]);
    expect(featureModules.every((m) => m.routes.length === 0)).toBe(true);
  });

  test("matches :params, keeps scopes apart, and maps handler errors to JSON", async () => {
    const seenParams: Record<string, string>[] = [];
    const route = (method: string, path: string, scope: "api" | "local", handler: FeatureRoute["handler"]): FeatureRoute => ({
      method,
      path,
      scope,
      handler,
    });
    const module: FeatureModule = {
      id: "test-module",
      capabilities: ["test"],
      routes: [
        route("GET", "/api/files/:id", "api", (ctx) => {
          seenParams.push(ctx.params);
          return ctx.json({ id: ctx.params.id, scope: ctx.scope, device: ctx.device?.id });
        }),
        route("POST", "/local/boom", "local", () => {
          throw new FeatureHttpError(409, "conflict");
        }),
        route("GET", "/local/crash", "local", () => {
          throw new Error("kaboom");
        }),
      ],
    };
    const registry = new FeatureRegistry([module]);
    const baseInput = {
      scope: "api" as const,
      device: { id: "dev_a" } as unknown as Parameters<typeof registry.handle>[3]["device"],
      req: new Request("http://x/api/files/a%20b.pdf", { method: "GET" }),
      url: new URL("http://x/api/files/a%20b.pdf"),
      events: new EventHub(),
      deviceState: new DeviceStateStore({ pcBatteryRoot: null }),
      clipboard: null as unknown as Parameters<typeof registry.handle>[3]["clipboard"],
      metaDir: "/tmp",
      incomingDir: "/tmp",
      host: { name: "host", port: 1, urls: [] },
      json: (data: unknown, status = 200) => new Response(JSON.stringify(data), { status }),
      readJson: async () => ({}),
      readText: async () => "",
      readBytes: async () => new Uint8Array(),
      contentLengthExceeds: () => false,
    };
    const ok = await registry.handle("GET", "/api/files/a%20b.pdf", "api", baseInput);
    expect(ok?.status).toBe(200);
    expect(await ok?.json()).toEqual({ id: "a b.pdf", scope: "api", device: "dev_a" });
    expect(seenParams).toEqual([{ id: "a b.pdf" }]);
    // Scope mismatch: an api route never matches a /local request.
    expect(await registry.handle("GET", "/api/files/x", "local", { ...baseInput, scope: "local" })).toBeNull();
    // Wrong method and unknown path do not match.
    expect(await registry.handle("DELETE", "/api/files/x", "api", baseInput)).toBeNull();
    expect(await registry.handle("GET", "/api/unknown", "api", baseInput)).toBeNull();
    // Segment-count mismatches do not match.
    expect(await registry.handle("GET", "/api/files/x/y", "api", baseInput)).toBeNull();
    const conflict = await registry.handle("POST", "/local/boom", "local", { ...baseInput, scope: "local", device: undefined });
    expect(conflict?.status).toBe(409);
    expect(await conflict?.json()).toEqual({ error: "conflict" });
    const crash = await registry.handle("GET", "/local/crash", "local", { ...baseInput, scope: "local" });
    expect(crash?.status).toBe(500);
    expect(await crash?.json()).toEqual({ error: "Internal error" });
  });

  test("body helpers enforce their byte caps and reject invalid JSON", async () => {
    const tooBig = new Request("http://x/f", {
      method: "POST",
      headers: { "Content-Type": "application/json", "Content-Length": "100" },
      body: "x".repeat(100),
    });
    await expect(readJsonBody(tooBig, 16)).rejects.toMatchObject({ status: 413, name: "FeatureHttpError" });
    const invalid = new Request("http://x/f", { method: "POST", body: "{not json" });
    await expect(readJsonBody(invalid, 64)).rejects.toMatchObject({ status: 400 });
    const ok = new Request("http://x/f", { method: "POST", body: JSON.stringify({ a: 1 }) });
    expect(await readJsonBody(ok, 64)).toEqual({ a: 1 });
    const text = new Request("http://x/f", { method: "POST", body: "hello" });
    expect(await readTextBody(text, 64)).toBe("hello");
  });
});

describe("hub endpoints on the daemon", () => {
  test("/local/status and the pair response advertise capabilities", async () => {
    const statusRes = await fetch(`${baseUrl}/local/status`, { headers: localAuth });
    expect(statusRes.status).toBe(200);
    const status = (await statusRes.json()) as Record<string, unknown>;
    expect(status.capabilities).toEqual([
      "clipboard",
      "files",
      "notifications",
      "media",
      "remote",
      "share",
      "ping",
      "battery",
      "commands",
    ]);
    // Existing fields stay intact for the desktop.
    expect(status.ok).toBe(true);
    expect(Array.isArray(status.urls)).toBe(true);
    expect(Array.isArray(status.pairedDevices)).toBe(true);

    const paired = await pairPhone();
    expect(paired.deviceToken.length).toBeGreaterThan(30);
    expect(paired.capabilities).toEqual([
      "clipboard",
      "files",
      "notifications",
      "media",
      "remote",
      "share",
      "ping",
      "battery",
      "commands",
    ]);
  });

  test("new endpoints sit behind device auth and the local admin gate", async () => {
    const paired = await pairPhone();
    expect((await fetch(`${baseUrl}/api/events`)).status).toBe(401);
    expect((await fetch(`${baseUrl}/api/events`, { method: "POST", body: "{}" })).status).toBe(401);
    expect((await fetch(`${baseUrl}/api/devices`)).status).toBe(401);
    expect(
      (await fetch(`${baseUrl}/api/events`, { headers: { Authorization: "Bearer wrong" } })).status,
    ).toBe(401);

    for (const path of ["/local/events?since=0&timeout=10", "/local/devices"]) {
      expect((await fetch(`${baseUrl}${path}`)).status).toBe(401);
      expect(
        (await fetch(`${baseUrl}${path}`, { headers: { "x-notesmax-admin-token": "bad" } })).status,
      ).toBe(401);
    }
    for (const path of ["/local/ping", "/local/clipboard"]) {
      const res = await fetch(`${baseUrl}${path}`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId: paired.deviceId, kind: "text", text: "hi" }),
      });
      expect(res.status).toBe(401);
    }
  });

  test("phone events flow to the desktop long-poll and update device state", async () => {
    const paired = await pairPhone("Pixel 9");
    const phone = phoneAuth(paired.deviceToken);
    const desktopPoll = fetch(`${baseUrl}/local/events?since=0&timeout=3000`, {
      headers: localAuth,
    }).then((r) => r.json() as Promise<{ events: Array<Record<string, unknown>>; cursor: number; resync?: boolean }>);

    const batteryRes = await fetch(`${baseUrl}/api/events`, {
      method: "POST",
      headers: phone,
      body: JSON.stringify({
        type: "battery",
        data: { level: 72, charging: true },
        from: "spoofed-device",
      }),
    });
    expect(batteryRes.status).toBe(200);
    expect(await batteryRes.json()).toEqual({ seq: 1 });

    const polled = await desktopPoll;
    expect(polled.cursor).toBe(1);
    expect(polled.resync).toBeUndefined();
    expect(polled.events).toHaveLength(1);
    expect(polled.events[0]).toMatchObject({
      seq: 1,
      from: paired.deviceId,
      to: "desktop",
      type: "battery",
      data: { level: 72, charging: true },
    });

    // State snapshot reflects battery, media, notification count and presence.
    const post = (type: string, data: Record<string, unknown>) =>
      fetch(`${baseUrl}/api/events`, {
        method: "POST",
        headers: phone,
        body: JSON.stringify({ type, data }),
      });
    expect((await post("media.state", { title: "Song", artist: "A", playing: true })).status).toBe(200);
    expect((await post("notification.posted", { key: "k1" })).status).toBe(200);
    expect((await post("notification.posted", { key: "k2" })).status).toBe(200);
    expect((await post("notification.removed", { key: "k1" })).status).toBe(200);

    const devicesRes = await fetch(`${baseUrl}/local/devices`, { headers: localAuth });
    expect(devicesRes.status).toBe(200);
    const devicesBody = (await devicesRes.json()) as {
      devices: Array<Record<string, unknown>>;
      capabilities: string[];
      desktop: Record<string, unknown>;
    };
    expect(devicesBody.capabilities).toContain("battery");
    expect(devicesBody.desktop).toMatchObject({
      name: expect.any(String),
      online: true,
      battery: { level: 86, charging: true },
    });
    expect(devicesBody.devices).toHaveLength(1);
    expect(devicesBody.devices[0]).toMatchObject({
      id: paired.deviceId,
      name: "Pixel 9",
      online: true,
      battery: { level: 72, charging: true },
      media: { title: "Song", artist: "A", playing: true },
      notificationCount: 1,
    });
    expect(typeof devicesBody.devices[0].lastSeenMs).toBe("number");
  });

  test("POST /api/events enforces the type whitelist, payload shape, caps and rate limit", async () => {
    const paired = await pairPhone();
    const phone = phoneAuth(paired.deviceToken);
    const post = (body: unknown, headers: Record<string, string> = phone) =>
      fetch(`${baseUrl}/api/events`, { method: "POST", headers, body: JSON.stringify(body) });

    const unknown = await post({ type: "clipboard.changed", data: {} });
    expect(unknown.status).toBe(400);
    expect(await unknown.json()).toEqual({ error: "Unsupported event type" });
    expect((await post({ type: "command.run", data: {} })).status).toBe(400);
    expect((await post({ data: {} })).status).toBe(400);
    expect((await post({ type: "ping", data: [{ message: "no" }] })).status).toBe(400);
    expect((await post({ type: "battery", data: { level: 500 } })).status).toBe(400);

    const big = await fetch(`${baseUrl}/api/events`, {
      method: "POST",
      headers: phone,
      body: JSON.stringify({ type: "ping", data: { message: "x".repeat(70_000) } }),
    });
    expect(big.status).toBe(413);

    let sawRateLimit = false;
    for (let i = 0; i < 80; i++) {
      const res = await post({ type: "ping", data: {} });
      if (res.status === 429) {
        sawRateLimit = true;
        break;
      }
    }
    expect(sawRateLimit).toBe(true);
  });

  test("ping from desktop targets one device and its poll receives it", async () => {
    const first = await pairPhone("First");
    const second = await pairPhone("Second");
    const phonePoll = fetch(`${baseUrl}/api/events?since=0&timeout=3000`, {
      headers: { Authorization: `Bearer ${first.deviceToken}` },
    }).then((r) => r.json() as Promise<{ events: Array<Record<string, unknown>>; cursor: number }>);

    const unknown = await fetch(`${baseUrl}/local/ping`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ deviceId: "nope" }),
    });
    expect(unknown.status).toBe(404);

    const ping = await fetch(`${baseUrl}/local/ping`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ deviceId: first.deviceId, message: "Where are you?" }),
    });
    expect(ping.status).toBe(200);
    const pingBody = (await ping.json()) as { ok: boolean; seq: number };
    expect(pingBody.ok).toBe(true);
    expect(pingBody.seq).toBe(1);

    const polled = await phonePoll;
    expect(polled.cursor).toBe(1);
    expect(polled.events).toHaveLength(1);
    expect(polled.events[0]).toMatchObject({
      seq: 1,
      from: "desktop",
      to: first.deviceId,
      type: "ping",
      data: { message: "Where are you?" },
    });

    // The other device never sees this device's ping; its poll times out empty.
    const otherPoll = await fetch(`${baseUrl}/api/events?since=0&timeout=40`, {
      headers: { Authorization: `Bearer ${second.deviceToken}` },
    });
    expect(otherPoll.status).toBe(200);
    expect(await otherPoll.json()).toEqual({ events: [], cursor: 1 });
  });

  test("/api/devices returns host, capabilities, PC battery and desktop presence", async () => {
    const paired = await pairPhone();
    const res = await fetch(`${baseUrl}/api/devices`, {
      headers: { Authorization: `Bearer ${paired.deviceToken}` },
    });
    expect(res.status).toBe(200);
    const body = (await res.json()) as Record<string, unknown>;
    expect(body.host).toEqual({ name: expect.any(String), deviceId: "desktop" });
    expect(body.capabilities).toContain("media");
    expect(body.battery).toEqual({ level: 86, charging: true });
    expect(body.media).toBeNull();
    expect(body.desktop).toEqual({ name: expect.any(String), online: true });
  });

  test("/local/clipboard records the clip and emits clipboard.changed to phones", async () => {
    const paired = await pairPhone();
    const phone = phoneAuth(paired.deviceToken);
    const phonePoll = fetch(`${baseUrl}/api/events?since=0&timeout=3000`, {
      headers: { Authorization: `Bearer ${paired.deviceToken}` },
    }).then((r) => r.json() as Promise<{ events: Array<Record<string, unknown>> }>);

    const before = await fetch(`${baseUrl}/api/clipboard`, {
      headers: { Authorization: `Bearer ${paired.deviceToken}` },
    });
    expect(await before.json()).toEqual({ changed: false, item: null });

    const bad = await fetch(`${baseUrl}/local/clipboard`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ kind: "video" }),
    });
    expect(bad.status).toBe(400);

    const push = await fetch(`${baseUrl}/local/clipboard`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ kind: "text", text: "hello from the pc" }),
    });
    expect(push.status).toBe(200);
    const pushed = (await push.json()) as { ok: boolean; sha256: string };
    expect(pushed.ok).toBe(true);
    expect(pushed.sha256).toMatch(/^[0-9a-f]{64}$/);

    const polled = await phonePoll;
    expect(polled.events).toHaveLength(1);
    expect(polled.events[0]).toMatchObject({
      from: "desktop",
      to: paired.deviceId,
      type: "clipboard.changed",
      data: { sha256: pushed.sha256, kind: "text" },
    });

    const after = await fetch(`${baseUrl}/api/clipboard`, {
      headers: phone,
    });
    const afterBody = (await after.json()) as { changed: boolean; item: { text: string } };
    expect(afterBody.changed).toBe(true);
    expect(afterBody.item.text).toBe("hello from the pc");
  });

  test("long-poll validation, timeout shape and the four-poll limit", async () => {
    const badSince = await fetch(`${baseUrl}/local/events?since=abc`, { headers: localAuth });
    expect(badSince.status).toBe(400);
    const empty = await fetch(`${baseUrl}/local/events?since=0&timeout=20`, { headers: localAuth });
    expect(empty.status).toBe(200);
    expect(await empty.json()).toEqual({ events: [], cursor: 0 });

    const polls = Array.from({ length: 5 }, () =>
      fetch(`${baseUrl}/local/events?since=0&timeout=300`, { headers: localAuth }),
    );
    const responses = await Promise.all(polls);
    const statuses = responses.map((r) => r.status).sort();
    expect(statuses).toEqual([200, 200, 200, 200, 409]);
  });

  test("a restarted daemon answers a stale cursor with resync", async () => {
    const paired = await pairPhone();
    const phone = phoneAuth(paired.deviceToken);
    await fetch(`${baseUrl}/api/events`, {
      method: "POST",
      headers: phone,
      body: JSON.stringify({ type: "ping", data: {} }),
    });
    const polled = (await (
      await fetch(`${baseUrl}/local/events?since=0&timeout=1000`, { headers: localAuth })
    ).json()) as { cursor: number; events: unknown[] };
    expect(polled.cursor).toBe(1);
    expect(polled.events).toHaveLength(1);

    daemon?.stop();
    daemon = null;
    setupDaemon();

    const afterRestart = await fetch(`${baseUrl}/local/events?since=1&timeout=50`, {
      headers: localAuth,
    });
    expect(afterRestart.status).toBe(200);
    const body = (await afterRestart.json()) as { events: unknown[]; cursor: number; resync?: boolean };
    expect(body.resync).toBe(true);
    expect(body.cursor).toBe(0);
    expect(body.events).toEqual([]);

    // The paired device token survives the restart and can still poll.
    const phoneRes = await fetch(`${baseUrl}/api/events?since=1&timeout=40`, {
      headers: { Authorization: `Bearer ${paired.deviceToken}` },
    });
    expect(phoneRes.status).toBe(200);
    expect(((await phoneRes.json()) as { resync?: boolean }).resync).toBe(true);
  });
});
