import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DESKTOP_IDENTITY, EventHub } from "./events";
import {
  CLIPBOARD_HISTORY_DEFAULT_LIMIT,
  CLIPBOARD_HISTORY_MAX_LIMIT,
  CLIPBOARD_HISTORY_TEXT_MAX_BYTES,
  parseHistoryLimit,
  readClipboardHistory,
  watchClipboardChanges,
  type CliphistRunner,
} from "./features/clipboard-events";
import { normalizeShare, SHARE_TEXT_MAX_BYTES } from "./features/share";
import { FeatureHttpError } from "./features/registry";
import { createSyncDaemon } from "./server";

let workDir = "";
let daemon: ReturnType<typeof createSyncDaemon> | null = null;
let baseUrl = "";
let localAuth: Record<string, string> = {};

function setupDaemon() {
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
}

beforeEach(() => {
  workDir = mkdtempSync(join(tmpdir(), "notesmax-share-test-"));
  writeFileSync(join(workDir, "notesmax.conf"), "[ai]\nenabled=false\n", "utf8");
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
  return (await pairRes.json()) as { deviceId: string; deviceToken: string };
}

function phoneAuth(deviceToken: string): Record<string, string> {
  return { Authorization: `Bearer ${deviceToken}`, "Content-Type": "application/json" };
}

function localPost(path: string, body: unknown, auth: Record<string, string> = localAuth) {
  return fetch(`${baseUrl}${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json", ...auth },
    body: JSON.stringify(body),
  });
}

function localGet(path: string, auth: Record<string, string> = localAuth) {
  return fetch(`${baseUrl}${path}`, { headers: auth });
}

function expectHttpError(fn: () => unknown, status: number) {
  try {
    fn();
  } catch (e) {
    expect(e).toBeInstanceOf(FeatureHttpError);
    expect((e as FeatureHttpError).status).toBe(status);
    return;
  }
  throw new Error(`expected FeatureHttpError(${status})`);
}

describe("normalizeShare", () => {
  test("accepts trimmed text and http/https URLs within the 8 KiB cap", () => {
    expect(normalizeShare({ kind: "text", text: "  hello world \n" })).toEqual({
      kind: "text",
      text: "hello world",
      bytes: 11,
    });
    expect(normalizeShare({ kind: "url", text: "https://example.com/a?b=1#c" })).toEqual({
      kind: "url",
      text: "https://example.com/a?b=1#c",
      bytes: 27,
    });
    expect(normalizeShare({ kind: "url", text: " http://example.com " }).text).toBe("http://example.com");
    // UTF-8 byte cap: 4096 two-byte chars = exactly 8192 bytes is allowed.
    const atCap = "é".repeat(SHARE_TEXT_MAX_BYTES / 2);
    expect(normalizeShare({ kind: "text", text: atCap }).bytes).toBe(SHARE_TEXT_MAX_BYTES);
  });

  test("rejects bad shapes, kinds, empty text, non-web URLs and oversize text", () => {
    expectHttpError(() => normalizeShare(null), 400);
    expectHttpError(() => normalizeShare([]), 400);
    expectHttpError(() => normalizeShare({ kind: "markdown", text: "x" }), 400);
    expectHttpError(() => normalizeShare({ kind: "text" }), 400);
    expectHttpError(() => normalizeShare({ kind: "text", text: "   " }), 400);
    expectHttpError(() => normalizeShare({ kind: "url", text: "not a url" }), 400);
    expectHttpError(() => normalizeShare({ kind: "url", text: "javascript:alert(1)" }), 400);
    expectHttpError(() => normalizeShare({ kind: "url", text: "file:///etc/passwd" }), 400);
    expectHttpError(() => normalizeShare({ kind: "text", text: "é".repeat(SHARE_TEXT_MAX_BYTES / 2 + 1) }), 413);
  });
});

describe("POST /local/share -> share.text event", () => {
  test("targets the device and delivers kind+text to its event stream", async () => {
    const phone = await pairPhone();
    const res = await localPost("/local/share", {
      deviceId: phone.deviceId,
      kind: "text",
      text: "  meet at 5  ",
    });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { ok: boolean; seq: number; deviceId: string; kind: string; bytes: number };
    expect(body.ok).toBe(true);
    expect(body.seq).toBeGreaterThan(0);
    expect(body.deviceId).toBe(phone.deviceId);
    expect(body.kind).toBe("text");
    expect(body.bytes).toBe("meet at 5".length);

    const poll = await fetch(`${baseUrl}/api/events?since=0&timeout=200`, {
      headers: phoneAuth(phone.deviceToken),
    });
    expect(poll.status).toBe(200);
    const stream = (await poll.json()) as {
      events: Array<{ seq: number; from: string; to: string; type: string; data: unknown }>;
    };
    const shareEvent = stream.events.find((e) => e.type === "share.text");
    expect(shareEvent).toBeDefined();
    expect(shareEvent?.from).toBe(DESKTOP_IDENTITY);
    expect(shareEvent?.to).toBe(phone.deviceId);
    expect(shareEvent?.data).toEqual({ kind: "text", text: "meet at 5" });
  });

  test("accepts URL shares and rejects malformed or oversize payloads", async () => {
    const phone = await pairPhone();
    const ok = await localPost("/local/share", {
      deviceId: phone.deviceId,
      kind: "url",
      text: "https://notesmex.example/doc",
    });
    expect(ok.status).toBe(200);

    const badKind = await localPost("/local/share", { deviceId: phone.deviceId, kind: "html", text: "x" });
    expect(badKind.status).toBe(400);
    const badUrl = await localPost("/local/share", {
      deviceId: phone.deviceId,
      kind: "url",
      text: "javascript:alert(1)",
    });
    expect(badUrl.status).toBe(400);
    const empty = await localPost("/local/share", { deviceId: phone.deviceId, kind: "text", text: "   " });
    expect(empty.status).toBe(400);
    const badDevice = await localPost("/local/share", { deviceId: "../dev", kind: "text", text: "x" });
    expect(badDevice.status).toBe(400);
    const unknownField = await localPost("/local/share", {
      deviceId: phone.deviceId,
      kind: "text",
      text: "x",
      extra: true,
    });
    expect(unknownField.status).toBe(400);
    const oversize = await localPost("/local/share", {
      deviceId: phone.deviceId,
      kind: "text",
      text: "a".repeat(SHARE_TEXT_MAX_BYTES + 1),
    });
    expect(oversize.status).toBe(413);
  });

  test("requires the local admin token", async () => {
    const phone = await pairPhone();
    const res = await localPost(
      "/local/share",
      { deviceId: phone.deviceId, kind: "text", text: "hi" },
      { "x-notesmax-admin-token": "wrong" },
    );
    expect(res.status).toBe(401);
  });

  test("phone -> desktop share.text flows through POST /api/events to the desktop stream", async () => {
    const phone = await pairPhone();
    const post = await fetch(`${baseUrl}/api/events`, {
      method: "POST",
      headers: phoneAuth(phone.deviceToken),
      body: JSON.stringify({ type: "share.text", data: { kind: "url", text: "https://example.com" } }),
    });
    expect(post.status).toBe(200);
    const { seq } = (await post.json()) as { seq: number };
    const desktop = await localGet(`/local/events?since=0&timeout=200`);
    const stream = (await desktop.json()) as {
      events: Array<{ seq: number; from: string; to: string; type: string; data: unknown }>;
    };
    const event = stream.events.find((e) => e.type === "share.text");
    expect(event?.seq).toBe(seq);
    expect(event?.from).toBe(phone.deviceId);
    expect(event?.to).toBe(DESKTOP_IDENTITY);
    expect(event?.data).toEqual({ kind: "url", text: "https://example.com" });
  });
});

describe("clipboard history provider", () => {
  interface FakeEntry {
    id: string;
    preview: string;
    text?: string;
  }

  function fakeRunner(entries: FakeEntry[]): { run: CliphistRunner; calls: string[][] } {
    const calls: string[][] = [];
    const listPhone = entries.map((e) => `${e.id}\t${e.preview}`).join("\n") + "\n";
    const encoder = new TextEncoder();
    const run: CliphistRunner = (args, stdin) => {
      calls.push(stdin === undefined ? [...args] : [...args, stdin]);
      if (args[0] === "list") return { exitCode: 0, stdout: encoder.encode(listPhone) };
      if (args[0] === "decode") {
        const id = (stdin ?? "").split("\t")[0];
        const entry = entries.find((e) => e.id === id);
        if (!entry || entry.text === undefined) return { exitCode: 0, stdout: new Uint8Array() };
        return { exitCode: 0, stdout: encoder.encode(entry.text) };
      }
      return { exitCode: 1, stdout: new Uint8Array() };
    };
    return { run, calls };
  }

  test("lists newest entries, decodes text only, and honors the limit", () => {
    const { run, calls } = fakeRunner([
      { id: "10", preview: "[[ binary data 178 KiB png 360x1400 ]]" },
      { id: "9", preview: "hello world", text: "hello world" },
      { id: "8", preview: "second text", text: "second text" },
    ]);
    const history = readClipboardHistory(2, run);
    expect(history.available).toBe(true);
    expect(history.items).toEqual([
      { id: "10", kind: "image", preview: "[[ binary data 178 KiB png 360x1400 ]]" },
      { id: "9", kind: "text", preview: "hello world", text: "hello world", bytes: 11 },
    ]);
    // list + one decode for the text entry; binary entries are never decoded.
    expect(calls.filter((c) => c[0] === "decode")).toHaveLength(1);
    expect(readClipboardHistory(10, run).items).toHaveLength(3);
  });

  test("caps decoded text at 8 KiB", () => {
    const big = "x".repeat(CLIPBOARD_HISTORY_TEXT_MAX_BYTES + 500);
    const { run } = fakeRunner([{ id: "1", preview: "xxxx", text: big }]);
    const history = readClipboardHistory(5, run);
    expect(history.items[0].bytes).toBe(big.length);
    expect(history.items[0].text).toHaveLength(CLIPBOARD_HISTORY_TEXT_MAX_BYTES);
  });

  test("degrades gracefully when cliphist is missing or list fails", () => {
    expect(readClipboardHistory(5, () => null)).toEqual({ available: false, items: [] });
    expect(
      readClipboardHistory(5, () => ({ exitCode: 1, stdout: new Uint8Array() })),
    ).toEqual({ available: false, items: [] });
    // Malformed lines are ignored rather than fatal.
    const encoder = new TextEncoder();
    const history = readClipboardHistory(5, (args) =>
      args[0] === "list"
        ? { exitCode: 0, stdout: encoder.encode("junk\n\n7\ttext one\n") }
        : { exitCode: 0, stdout: encoder.encode("text one") },
    );
    expect(history.available).toBe(true);
    expect(history.items.map((i) => i.id)).toEqual(["7"]);
  });

  test("parseHistoryLimit defaults and clamps", () => {
    expect(parseHistoryLimit(null)).toBe(CLIPBOARD_HISTORY_DEFAULT_LIMIT);
    expect(parseHistoryLimit("")).toBe(CLIPBOARD_HISTORY_DEFAULT_LIMIT);
    expect(parseHistoryLimit("abc")).toBe(CLIPBOARD_HISTORY_DEFAULT_LIMIT);
    expect(parseHistoryLimit("0")).toBe(CLIPBOARD_HISTORY_DEFAULT_LIMIT);
    expect(parseHistoryLimit("2")).toBe(2);
    expect(parseHistoryLimit("999")).toBe(CLIPBOARD_HISTORY_MAX_LIMIT);
  });
});

describe("GET /local/clipboard/history", () => {
  test("returns a well-formed history response and requires the admin token", async () => {
    const res = await localGet("/local/clipboard/history?limit=2");
    expect(res.status).toBe(200);
    const body = (await res.json()) as {
      available: boolean;
      limit: number;
      items: Array<{ id: string; kind: string; preview: string; text?: string }>;
    };
    expect(body.limit).toBe(2);
    expect(typeof body.available).toBe("boolean");
    expect(Array.isArray(body.items)).toBe(true);
    expect(body.items.length).toBeLessThanOrEqual(2);
    for (const item of body.items) {
      expect(/^\d+$/.test(item.id)).toBe(true);
      expect(item.kind === "text" || item.kind === "image").toBe(true);
      expect(typeof item.preview).toBe("string");
      if (item.kind === "image") expect(item.text).toBeUndefined();
    }

    const clamped = await localGet("/local/clipboard/history?limit=notanumber");
    expect(clamped.status).toBe(200);
    expect(((await clamped.json()) as { limit: number }).limit).toBe(CLIPBOARD_HISTORY_DEFAULT_LIMIT);

    const unauthorized = await localGet("/local/clipboard/history", {});
    expect(unauthorized.status).toBe(401);
  });
});

describe("watchClipboardChanges", () => {
  const delay = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

  test("emits clipboard.changed to every paired device when the clip sha changes", async () => {
    const hub = new EventHub();
    let latest: { sha256: string; kind: string } | null = { sha256: "sha-one", kind: "text" };
    const stop = watchClipboardChanges({
      events: hub,
      clipboard: { getLatest: () => latest },
      listDeviceIds: () => ["dev_a", "dev_b"],
      intervalMs: 100,
    });
    await delay(180);
    // Initial clip is not re-announced.
    expect(hub.snapshot(0, "dev_a").events).toEqual([]);

    latest = { sha256: "sha-two", kind: "image" };
    await delay(220);
    const aEvents = hub.snapshot(0, "dev_a").events;
    expect(aEvents).toHaveLength(1);
    expect(aEvents[0]).toMatchObject({
      from: DESKTOP_IDENTITY,
      to: "dev_a",
      type: "clipboard.changed",
      data: { sha256: "sha-two", kind: "image" },
    });
    expect(hub.snapshot(0, "dev_b").events.map((e) => e.data)).toEqual([
      { sha256: "sha-two", kind: "image" },
    ]);

    // A sha already announced by the hub (e.g. the /local/clipboard route)
    // is not emitted a second time.
    latest = { sha256: "sha-three", kind: "text" };
    hub.publish(DESKTOP_IDENTITY, "clipboard.changed", { sha256: "sha-three", kind: "text" }, "dev_a");
    hub.publish(DESKTOP_IDENTITY, "clipboard.changed", { sha256: "sha-three", kind: "text" }, "dev_b");
    await delay(250);
    expect(hub.snapshot(0, "dev_a").events).toHaveLength(2);
    expect(hub.snapshot(0, "dev_b").events).toHaveLength(2);

    stop();
    latest = { sha256: "sha-four", kind: "text" };
    await delay(220);
    expect(hub.snapshot(0, "dev_a").events).toHaveLength(2);
  });
});
