import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  DISMISS_BODY_MAX_BYTES,
  LIST_BURST,
  NOTIFICATION_LIST_LIMIT,
  NOTIFICATION_RING_CAPACITY,
  NOTIFICATION_TTL_MS,
  NotificationRing,
  TokenBucketLimiter,
  normalizeNotification,
  REPLY_BODY_MAX_BYTES,
  REPLY_MAX_BYTES,
  notificationsModule,
} from "./features/notifications";
import { EventHub } from "./events";
import { createSyncDaemon } from "./server";

let workDir = "";
let daemon: ReturnType<typeof createSyncDaemon> | null = null;
let baseUrl = "";
let localAuth: Record<string, string> = {};

beforeEach(() => {
  workDir = mkdtempSync(join(tmpdir(), "notesmax-notifications-test-"));
  writeFileSync(join(workDir, "notesmax.conf"), "[ai]\nenabled=false\n", "utf8");
  daemon = createSyncDaemon({
    vaultDir: join(workDir, "vault"),
    port: 0,
    host: "127.0.0.1",
    notesmaxConfPath: join(workDir, "notesmax.conf"),
    enableSystemClipboard: false,
    pcBatteryRoot: join(workDir, "power_supply"),
  });
  baseUrl = `http://127.0.0.1:${daemon.server.port}`;
  const token = readFileSync(
    join(workDir, "vault", ".notesmax-sync", "local-admin.token"),
    "utf8",
  ).trim();
  localAuth = { "x-notesmax-admin-token": token };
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

function postPhoneEvent(token: string, type: string, data: Record<string, unknown>) {
  return fetch(`${baseUrl}/api/events`, {
    method: "POST",
    headers: phoneAuth(token),
    body: JSON.stringify({ type, data }),
  });
}

async function listNotifications(deviceId?: string) {
  const suffix = deviceId ? `?deviceId=${encodeURIComponent(deviceId)}` : "";
  const res = await fetch(`${baseUrl}/local/notifications${suffix}`, { headers: localAuth });
  const body = (await res.json()) as {
    notifications: Array<Record<string, unknown>>;
    count: number;
  };
  return { status: res.status, body };
}

async function notificationCount(deviceId: string): Promise<number> {
  const res = await fetch(`${baseUrl}/local/devices`, { headers: localAuth });
  const body = (await res.json()) as {
    devices: Array<{ id: string; notificationCount: number }>;
  };
  return body.devices.find((d) => d.id === deviceId)?.notificationCount ?? -1;
}

function postLocal(path: string, body: unknown) {
  return fetch(`${baseUrl}${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json", ...localAuth },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}

function collectFiles(dir: string): string[] {
  const out: string[] = [];
  for (const name of readdirSync(dir)) {
    const abs = join(dir, name);
    if (statSync(abs).isDirectory()) out.push(...collectFiles(abs));
    else out.push(abs);
  }
  return out;
}

describe("NotificationRing", () => {
  test("normalizes whitelisted fields and rejects malformed or sensitive payloads", () => {
    const nowMs = 1_000_000;
    const entry = normalizeNotification(
      "dev_a",
      {
        key: " com.whatsapp|tag|1 ",
        appName: "WhatsApp",
        appPackage: "com.whatsapp",
        title: "Asha",
        text: "Hi\r\n\u0000there",
        tsMs: 999_000,
        hasReply: true,
        isSensitive: false,
        extra: "must not be kept",
      },
      nowMs,
    );
    expect(entry).toEqual({
      deviceId: "dev_a",
      key: "com.whatsapp|tag|1",
      appName: "WhatsApp",
      appPackage: "com.whatsapp",
      title: "Asha",
      text: "Hi\nthere",
      tsMs: 999_000,
      receivedAtMs: nowMs,
      hasReply: true,
    });
    expect(Object.keys(entry!)).not.toContain("extra");

    expect(normalizeNotification("dev_a", { key: "k", isSensitive: true, text: "123456" }, nowMs)).toBeNull();
    expect(normalizeNotification("dev_a", { key: "" }, nowMs)).toBeNull();
    expect(normalizeNotification("dev_a", { key: "x".repeat(257) }, nowMs)).toBeNull();
    expect(normalizeNotification("dev_a", { text: "no key" }, nowMs)).toBeNull();
    expect(normalizeNotification("dev_a", null, nowMs)).toBeNull();
    expect(normalizeNotification("dev_a", ["k"], nowMs)).toBeNull();

    const capped = normalizeNotification(
      "dev_a",
      { key: "k", title: "t".repeat(500), text: "b".repeat(5000), tsMs: -5 },
      nowMs,
    )!;
    expect(capped.title.length).toBe(256);
    expect(capped.text.length).toBe(2048);
    expect(capped.tsMs).toBe(nowMs);
    expect(capped.hasReply).toBe(false);
  });

  test("replaces duplicate keys, lists newest first and caps the response", () => {
    let nowMs = 10_000;
    const ring = new NotificationRing({ now: () => nowMs });
    for (let i = 1; i <= 60; i++) {
      nowMs += 10;
      ring.posted("dev_a", { key: `k${i}`, title: `Title ${i}` });
    }
    expect(ring.size).toBe(60);
    expect(ring.count("dev_a")).toBe(60);
    const list = ring.list("dev_a");
    expect(list).toHaveLength(NOTIFICATION_LIST_LIMIT);
    expect(list[0].key).toBe("k60");
    expect(list[NOTIFICATION_LIST_LIMIT - 1].key).toBe("k11");

    nowMs += 10;
    ring.posted("dev_a", { key: "k60", title: "Edited" });
    expect(ring.count("dev_a")).toBe(60);
    expect(ring.list("dev_a")[0]).toMatchObject({ key: "k60", title: "Edited", receivedAtMs: nowMs });

    expect(ring.removed("dev_a", "k60")).toBe(true);
    expect(ring.removed("dev_a", "k60")).toBe(false);
    expect(ring.count("dev_a")).toBe(59);
    expect(ring.removedByEvent("dev_a", { key: "k59" })).toBe(true);
    expect(ring.removedByEvent("dev_a", { nope: true })).toBe(false);
    expect(ring.count("dev_a")).toBe(58);
  });

  test("keeps devices apart, expires after ten minutes and caps ring size", () => {
    let nowMs = 1_000;
    const ring = new NotificationRing({ now: () => nowMs });
    ring.posted("dev_a", { key: "a1", title: "A1" });
    ring.posted("dev_b", { key: "a1", title: "B1" });
    ring.posted("dev_b", { key: "b2", title: "B2" });
    expect(ring.count("dev_a")).toBe(1);
    expect(ring.count("dev_b")).toBe(2);
    expect(ring.list("dev_a")).toHaveLength(1);
    expect(ring.list("dev_b").map((n) => n.key)).toEqual(["b2", "a1"]);
    expect(ring.list().map((n) => n.key)).toEqual(["b2", "a1", "a1"]);

    nowMs += NOTIFICATION_TTL_MS + 1;
    expect(ring.list("dev_b")).toEqual([]);
    expect(ring.count("dev_b")).toBe(0);
    expect(ring.size).toBe(0);

    const small = new NotificationRing({ capacity: 3 });
    for (let i = 0; i < 5; i++) small.posted("dev_x", { key: `k${i}` });
    expect(small.count("dev_x")).toBe(3);
    expect(small.list("dev_x").map((n) => n.key)).toEqual(["k4", "k3", "k2"]);
    expect(NOTIFICATION_RING_CAPACITY).toBe(200);
  });
});

describe("TokenBucketLimiter", () => {
  test("allows a burst, then refills over time and evicts old buckets", () => {
    let nowMs = 0;
    const limiter = new TokenBucketLimiter(5, 10, () => nowMs, 2);
    for (let i = 0; i < 10; i++) expect(limiter.take("a")).toBe(true);
    expect(limiter.take("a")).toBe(false);
    nowMs = 1_000;
    expect(limiter.take("a")).toBe(true);
    expect(limiter.take("a")).toBe(true);
    expect(limiter.take("b")).toBe(true);
    expect(limiter.take("c")).toBe(true);
    // Adding "c" evicted the oldest bucket ("a").
    expect(limiter.take("a")).toBe(true);
  });
});

describe("notifications module", () => {
  test("exposes its stable id, capability and three local routes", () => {
    expect(notificationsModule.id).toBe("notifications");
    expect(notificationsModule.capabilities).toEqual(["notifications"]);
    expect(notificationsModule.routes.map((r) => `${r.method} ${r.path}`)).toEqual([
      "GET /local/notifications",
      "POST /local/notifications/reply",
      "POST /local/notifications/dismiss",
    ]);
  });

  test("mirrors posted notifications in memory, dedupes keys and updates device count", async () => {
    const paired = await pairPhone();
    expect(paired.capabilities).toContain("notifications");

    expect(
      (
        await postPhoneEvent(paired.deviceToken, "notification.posted", {
          key: "com.whatsapp|chat1|1",
          appName: "WhatsApp",
          appPackage: "com.whatsapp",
          title: "Asha",
          text: "Secret message body 7391",
          tsMs: 1_700_000_000_000,
          hasReply: true,
          isSensitive: false,
          extraField: "must be stripped",
        })
      ).status,
    ).toBe(200);
    expect(
      (
        await postPhoneEvent(paired.deviceToken, "notification.posted", {
          key: "com.android.sms|2",
          appName: "Messages",
          appPackage: "com.android.sms",
          title: "Bank",
          text: "Code 0000",
          hasReply: false,
        })
      ).status,
    ).toBe(200);

    const first = await listNotifications(paired.deviceId);
    expect(first.status).toBe(200);
    expect(first.body.count).toBe(2);
    expect(first.body.notifications).toHaveLength(2);
    expect(first.body.notifications[0]).toEqual({
      deviceId: paired.deviceId,
      key: "com.android.sms|2",
      appName: "Messages",
      appPackage: "com.android.sms",
      title: "Bank",
      text: "Code 0000",
      tsMs: expect.any(Number),
      receivedAtMs: expect.any(Number),
      hasReply: false,
    });
    expect(first.body.notifications[1]).toMatchObject({
      key: "com.whatsapp|chat1|1",
      title: "Asha",
      text: "Secret message body 7391",
      tsMs: 1_700_000_000_000,
      hasReply: true,
    });
    expect(first.body.notifications[1]).not.toHaveProperty("extraField");
    expect(await notificationCount(paired.deviceId)).toBe(2);

    // Re-posting the same key replaces the row instead of double counting.
    await postPhoneEvent(paired.deviceToken, "notification.posted", {
      key: "com.android.sms|2",
      title: "Bank",
      text: "Code 9999",
      hasReply: false,
    });
    expect(await notificationCount(paired.deviceId)).toBe(2);
    const replaced = await listNotifications(paired.deviceId);
    expect(replaced.body.notifications[0]).toMatchObject({ key: "com.android.sms|2", text: "Code 9999" });

    // Sensitive notifications are never mirrored or counted.
    await postPhoneEvent(paired.deviceToken, "notification.posted", {
      key: "com.bank|secure",
      title: "OTP",
      text: "123456",
      isSensitive: true,
    });
    expect(await notificationCount(paired.deviceId)).toBe(2);
    expect((await listNotifications(paired.deviceId)).body.notifications).toHaveLength(2);

    // Malformed posted payloads (missing key) are dropped from the count.
    await postPhoneEvent(paired.deviceToken, "notification.posted", { title: "no key" });
    expect(await notificationCount(paired.deviceId)).toBe(2);

    // Removal by key drops the row and the count.
    expect(
      (await postPhoneEvent(paired.deviceToken, "notification.removed", { key: "com.whatsapp|chat1|1" }))
        .status,
    ).toBe(200);
    expect(await notificationCount(paired.deviceId)).toBe(1);
    const after = await listNotifications(paired.deviceId);
    expect(after.body.notifications.map((n) => n.key)).toEqual(["com.android.sms|2"]);
    expect(after.body.count).toBe(1);

    // Another device's filter does not leak rows.
    const other = await pairPhone("Second");
    expect((await listNotifications(other.deviceId)).body.notifications).toEqual([]);
    // Listing without a device filter returns all live rows.
    expect((await listNotifications()).body.notifications).toHaveLength(1);
  });

  test("notification content is never persisted to disk", async () => {
    const paired = await pairPhone();
    const secrets = ["Secret message body 7391", "Asha", "com.whatsapp"];
    await postPhoneEvent(paired.deviceToken, "notification.posted", {
      key: "com.whatsapp|chat1|1",
      appName: "WhatsApp",
      appPackage: "com.whatsapp",
      title: "Asha",
      text: "Secret message body 7391",
      hasReply: true,
    });
    await postLocal("/local/notifications/reply", {
      deviceId: paired.deviceId,
      key: "com.whatsapp|chat1|1",
      text: "Reply secret 5512",
    });
    const metaDir = join(workDir, "vault", ".notesmax-sync");
    const files = collectFiles(metaDir);
    expect(files.length).toBeGreaterThan(0);
    for (const file of files) {
      const content = readFileSync(file, "utf8");
      for (const secret of [...secrets, "Reply secret 5512"]) {
        expect(content).not.toContain(secret);
      }
    }
  });

  test("reply validates input and emits a targeted notification.reply to the phone", async () => {
    const first = await pairPhone("First");
    const second = await pairPhone("Second");
    await postPhoneEvent(first.deviceToken, "notification.posted", {
      key: "com.whatsapp|chat1|1",
      title: "Asha",
      text: "Hi",
      hasReply: true,
    });

    const phonePoll = fetch(`${baseUrl}/api/events?since=0&timeout=3000`, {
      headers: { Authorization: `Bearer ${first.deviceToken}` },
    }).then(
      (r) =>
        r.json() as Promise<{
          events: Array<{ type: string; from: string; to: string; data: Record<string, unknown> }>;
        }>,
    );
    const otherPoll = fetch(`${baseUrl}/api/events?since=0&timeout=250`, {
      headers: { Authorization: `Bearer ${second.deviceToken}` },
    }).then((r) => r.json() as Promise<{ events: unknown[] }>);

    // Validation failures
    expect(
      (
        await postLocal("/local/notifications/reply", {
          deviceId: "missing-device",
          key: "k",
          text: "hello",
        })
      ).status,
    ).toBe(404);
    expect(
      (
        await postLocal("/local/notifications/reply", {
          deviceId: first.deviceId,
          text: "hello",
        })
      ).status,
    ).toBe(400);
    expect(
      (
        await postLocal("/local/notifications/reply", {
          deviceId: first.deviceId,
          key: "com.whatsapp|chat1|1",
          text: "   ",
        })
      ).status,
    ).toBe(400);
    expect(
      (
        await postLocal("/local/notifications/reply", {
          deviceId: first.deviceId,
          key: "com.whatsapp|chat1|1",
          text: "x".repeat(REPLY_MAX_BYTES + 1),
        })
      ).status,
    ).toBe(413);
    // Multi-byte text is capped by bytes, not characters.
    expect(
      (
        await postLocal("/local/notifications/reply", {
          deviceId: first.deviceId,
          key: "com.whatsapp|chat1|1",
          text: "é".repeat(REPLY_MAX_BYTES / 2 + 1),
        })
      ).status,
    ).toBe(413);
    expect(
      (await postLocal("/local/notifications/reply", "{not json")).status,
    ).toBe(400);
    expect(
      (
        await fetch(`${baseUrl}/local/notifications/reply`, {
          method: "POST",
          headers: localAuth,
          body: JSON.stringify({ deviceId: first.deviceId, key: "k", text: "hello" }),
        })
      ).status,
    ).toBe(403);
    expect(
      (
        await fetch(`${baseUrl}/local/notifications/reply`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ deviceId: first.deviceId, key: "k", text: "hello" }),
        })
      ).status,
    ).toBe(401);

    const reply = await postLocal("/local/notifications/reply", {
      deviceId: first.deviceId,
      key: "com.whatsapp|chat1|1",
      text: "On my way",
    });
    expect(reply.status).toBe(200);
    const replyBody = (await reply.json()) as { ok: boolean; seq: number };
    expect(replyBody.ok).toBe(true);
    expect(replyBody.seq).toBeGreaterThan(0);

    const polled = await phonePoll;
    expect(polled.events).toHaveLength(1);
    expect(polled.events[0]).toMatchObject({
      type: "notification.reply",
      from: "desktop",
      to: first.deviceId,
      data: { key: "com.whatsapp|chat1|1", text: "On my way" },
    });
    expect((await otherPoll).events).toEqual([]);
    // Replying leaves the mirrored notification live.
    expect((await listNotifications(first.deviceId)).body.notifications).toHaveLength(1);
  });

  test("dismiss removes the mirrored row and emits a targeted notification.dismiss", async () => {
    const paired = await pairPhone();
    const phone = phoneAuth(paired.deviceToken);
    await postPhoneEvent(paired.deviceToken, "notification.posted", {
      key: "k1",
      title: "One",
      text: "body",
    });
    expect(await notificationCount(paired.deviceId)).toBe(1);

    const phonePoll = fetch(`${baseUrl}/api/events?since=0&timeout=3000`, {
      headers: { Authorization: `Bearer ${paired.deviceToken}` },
    }).then(
      (r) =>
        r.json() as Promise<{
          events: Array<{ type: string; from: string; to: string; data: Record<string, unknown> }>;
        }>,
    );

    expect(
      (await postLocal("/local/notifications/dismiss", { deviceId: "nope", key: "k1" })).status,
    ).toBe(404);
    expect(
      (await postLocal("/local/notifications/dismiss", { deviceId: paired.deviceId })).status,
    ).toBe(400);
    expect(
      (
        await postLocal("/local/notifications/dismiss", {
          deviceId: paired.deviceId,
          key: "k".repeat(257),
        })
      ).status,
    ).toBe(400);
    expect(
      (
        await fetch(`${baseUrl}/local/notifications/dismiss`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ deviceId: paired.deviceId, key: "k1" }),
        })
      ).status,
    ).toBe(401);

    const dismiss = await postLocal("/local/notifications/dismiss", {
      deviceId: paired.deviceId,
      key: "k1",
    });
    expect(dismiss.status).toBe(200);
    expect((await dismiss.json()) as { ok: boolean }).toMatchObject({ ok: true });

    expect(await notificationCount(paired.deviceId)).toBe(0);
    expect((await listNotifications(paired.deviceId)).body.notifications).toEqual([]);

    const polled = await phonePoll;
    expect(polled.events).toHaveLength(1);
    expect(polled.events[0]).toMatchObject({
      type: "notification.dismiss",
      from: "desktop",
      to: paired.deviceId,
      data: { key: "k1" },
    });

    // A phone-side removal for the same key is idempotent.
    expect((await postPhoneEvent(paired.deviceToken, "notification.removed", { key: "k1" })).status).toBe(
      200,
    );
    expect(await notificationCount(paired.deviceId)).toBe(0);
    // The token was consumed by the auth failure above, so the phone's bearer is still valid.
    expect((await fetch(`${baseUrl}/api/devices`, { headers: phone })).status).toBe(200);
  });

  test("caps request bodies and rate-limits reply, dismiss and list calls", async () => {
    const paired = await pairPhone();
    await postPhoneEvent(paired.deviceToken, "notification.posted", {
      key: "k1",
      title: "One",
    });

    // POST /api/events keeps its 64 KiB body cap for notification payloads.
    const huge = await fetch(`${baseUrl}/api/events`, {
      method: "POST",
      headers: phoneAuth(paired.deviceToken),
      body: JSON.stringify({
        type: "notification.posted",
        data: { key: "big", title: "t", text: "x".repeat(70_000) },
      }),
    });
    expect(huge.status).toBe(413);

    // Reply/dismiss bodies larger than their JSON caps are rejected before parsing.
    const oversizedReply = await fetch(`${baseUrl}/local/notifications/reply`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        key: "k1",
        text: "x",
        pad: "y".repeat(REPLY_BODY_MAX_BYTES),
      }),
    });
    expect(oversizedReply.status).toBe(413);
    const oversizedDismiss = await fetch(`${baseUrl}/local/notifications/dismiss`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        key: "k1",
        pad: "y".repeat(DISMISS_BODY_MAX_BYTES),
      }),
    });
    expect(oversizedDismiss.status).toBe(413);

    let sawReplyLimit = false;
    for (let i = 0; i < 40; i++) {
      const res = await postLocal("/local/notifications/reply", {
        deviceId: paired.deviceId,
        key: "k1",
        text: "ok",
      });
      if (res.status === 429) {
        sawReplyLimit = true;
        expect(await res.json()).toEqual({ error: "Too many replies" });
        break;
      }
      expect(res.status).toBe(200);
    }
    expect(sawReplyLimit).toBe(true);

    let sawDismissLimit = false;
    for (let i = 0; i < 60; i++) {
      const res = await postLocal("/local/notifications/dismiss", {
        deviceId: paired.deviceId,
        key: "k1",
      });
      if (res.status === 429) {
        sawDismissLimit = true;
        expect(await res.json()).toEqual({ error: "Too many dismissals" });
        break;
      }
      expect(res.status).toBe(200);
    }
    expect(sawDismissLimit).toBe(true);

    let sawListLimit = false;
    for (let i = 0; i < LIST_BURST + 20; i++) {
      const res = await fetch(`${baseUrl}/local/notifications?deviceId=${paired.deviceId}`, {
        headers: localAuth,
      });
      if (res.status === 429) {
        sawListLimit = true;
        expect(await res.json()).toEqual({ error: "Too many requests" });
        break;
      }
      expect(res.status).toBe(200);
    }
    expect(sawListLimit).toBe(true);
  });

  test("invalid payload shapes and local auth gate on the list route", async () => {
    expect((await fetch(`${baseUrl}/local/notifications`)).status).toBe(401);
    expect(
      (
        await fetch(`${baseUrl}/local/notifications`, {
          headers: { "x-notesmax-admin-token": "bad" },
        })
      ).status,
    ).toBe(401);
    expect(
      (
        await fetch(`${baseUrl}/local/notifications?deviceId=${"d".repeat(129)}`, {
          headers: localAuth,
        })
      ).status,
    ).toBe(400);
    const ok = await listNotifications("unknown-device");
    expect(ok.status).toBe(200);
    expect(ok.body).toEqual({ notifications: [], count: 0 });

    const paired = await pairPhone();
    // Non-object / array payloads to the reply route are rejected.
    expect((await postLocal("/local/notifications/reply", "[]")).status).toBe(400);
    expect((await postLocal("/local/notifications/reply", "null")).status).toBe(400);
    expect(
      (
        await postLocal("/local/notifications/reply", {
          deviceId: 42,
          key: "k",
          text: "x",
        })
      ).status,
    ).toBe(400);
    // A reply body at the exact 4 KiB cap is accepted.
    const exact = await postLocal("/local/notifications/reply", {
      deviceId: paired.deviceId,
      key: "k-exact",
      text: "x".repeat(REPLY_MAX_BYTES),
    });
    expect(exact.status).toBe(404);
  });
});

describe("notifications module with a bare hub", () => {
  test("init subscribes once and counts events for multiple devices", async () => {
    const hub = new EventHub();
    const { DeviceStateStore } = await import("./device-state");
    const state = new DeviceStateStore({ pcBatteryRoot: null });
    notificationsModule.init?.({ events: hub, deviceState: state, metaDir: "", incomingDir: "" });
    notificationsModule.init?.({ events: hub, deviceState: state, metaDir: "", incomingDir: "" });
    hub.publish("dev_a", "notification.posted", { key: "k1", title: "A" });
    hub.publish("dev_b", "notification.posted", { key: "k1", title: "B" });
    hub.publish("dev_b", "notification.posted", { key: "k2", title: "B2" });
    expect(state.get("dev_a")?.notificationCount).toBe(1);
    expect(state.get("dev_b")?.notificationCount).toBe(2);
    hub.publish("dev_b", "notification.removed", { key: "k1" });
    expect(state.get("dev_b")?.notificationCount).toBe(1);
    // Desktop-originated events are ignored by the mirror.
    hub.publish("desktop", "notification.posted", { key: "spoof", title: "nope" });
    expect(state.get("desktop")).toBeUndefined();
  });
});
