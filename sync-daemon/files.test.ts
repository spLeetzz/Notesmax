import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  activeUploadCount,
  DEFAULT_MAX_FILE_BYTES,
  DEFAULT_OFFER_TTL_MS,
  filesModule,
  maxFileBytes,
  offerTtlMs,
  sanitizeFilename,
  sanitizeMime,
} from "./features/files";
import { createSyncDaemon } from "./server";

let workDir = "";
let incomingDir = "";
let daemon: ReturnType<typeof createSyncDaemon> | null = null;
let baseUrl = "";
let localAuth: Record<string, string> = {};
const savedEnv: Record<string, string | undefined> = {};

function startDaemon() {
  const vaultDir = join(workDir, "vault");
  daemon = createSyncDaemon({
    vaultDir,
    port: 0,
    host: "127.0.0.1",
    notesmaxConfPath: join(workDir, "notesmax.conf"),
    enableSystemClipboard: false,
    incomingDir,
    pcBatteryRoot: null,
  });
  baseUrl = `http://127.0.0.1:${daemon.server.port}`;
  const token = readFileSync(join(vaultDir, ".notesmax-sync", "local-admin.token"), "utf8").trim();
  localAuth = { "x-notesmax-admin-token": token };
}

beforeEach(() => {
  for (const key of ["NOTESMAX_FILE_MAX_BYTES", "NOTESMAX_FILE_OFFER_TTL_MS", "NOTESMAX_FILE_CLEANUP_DELAY_MS"]) {
    savedEnv[key] = process.env[key];
    delete process.env[key];
  }
  process.env.NOTESMAX_FILE_CLEANUP_DELAY_MS = "30";
  workDir = mkdtempSync(join(tmpdir(), "notesmax-files-test-"));
  incomingDir = join(workDir, "incoming");
  writeFileSync(join(workDir, "notesmax.conf"), "[ai]\nenabled=false\n", "utf8");
  startDaemon();
});

afterEach(() => {
  daemon?.stop();
  daemon = null;
  for (const [key, value] of Object.entries(savedEnv)) {
    if (value === undefined) delete process.env[key];
    else process.env[key] = value;
  }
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
  return { Authorization: `Bearer ${deviceToken}` };
}

async function pollEvents(path: string, headers: Record<string, string>, timeout = 100) {
  const res = await fetch(`${baseUrl}${path}?since=0&timeout=${timeout}`, { headers });
  expect(res.status).toBe(200);
  return (await res.json()) as { events: Array<Record<string, any>>; cursor: number };
}

describe("name and mime hygiene", () => {
  test("sanitizeFilename covers traversal, separators, control chars and dots", () => {
    expect(sanitizeFilename("photo.jpg")).toBe("photo.jpg");
    expect(sanitizeFilename("../../etc/passwd")).toBe("passwd");
    expect(sanitizeFilename("a/b\\c.txt")).toBe("c.txt");
    expect(sanitizeFilename("..hidden")).toBe("hidden");
    expect(sanitizeFilename(".secret")).toBe("secret");
    expect(sanitizeFilename("a\u0000b\u001fc\u007f.txt")).toBe("abc.txt");
    expect(sanitizeFilename("a..b.txt")).toBe("a_b.txt");
    expect(sanitizeFilename("evil....")).toBe("evil_");
    expect(sanitizeFilename("...")).toBe("file");
    expect(sanitizeFilename("")).toBe("file");
    expect(sanitizeFilename("/")).toBe("file");
    expect(sanitizeFilename(" ")).toBe("file");
    // Unicode is preserved and capped at 180 UTF-8 bytes without splitting a code point.
    const longAscii = sanitizeFilename("x".repeat(400) + ".txt");
    expect(Buffer.byteLength(longAscii, "utf8")).toBeLessThanOrEqual(180);
    const longEmoji = sanitizeFilename("😀".repeat(100));
    expect(Buffer.byteLength(longEmoji, "utf8")).toBeLessThanOrEqual(180);
    expect(longEmoji.length).toBeGreaterThan(0);
    expect(longEmoji).not.toContain("\uFFFD");
    // Windows-style drive prefix is discarded with the directory part.
    expect(sanitizeFilename("C:\\Users\\me\\notes.md")).toBe("notes.md");
  });

  test("sanitizeMime only accepts type/subtype tokens", () => {
    expect(sanitizeMime("image/PNG")).toBe("image/png");
    expect(sanitizeMime("application/pdf")).toBe("application/pdf");
    expect(sanitizeMime("text/plain; charset=utf-8")).toBe("application/octet-stream");
    expect(sanitizeMime("nope")).toBe("application/octet-stream");
    expect(sanitizeMime(null)).toBe("application/octet-stream");
    expect(sanitizeMime("image/" + "a".repeat(200))).toBe("application/octet-stream");
  });

  test("caps and TTL defaults are 512 MiB and 24 h; env overrides win", () => {
    expect(maxFileBytes()).toBe(DEFAULT_MAX_FILE_BYTES);
    expect(DEFAULT_MAX_FILE_BYTES).toBe(512 * 1024 * 1024);
    expect(offerTtlMs()).toBe(DEFAULT_OFFER_TTL_MS);
    expect(DEFAULT_OFFER_TTL_MS).toBe(24 * 60 * 60 * 1000);
    process.env.NOTESMAX_FILE_MAX_BYTES = "2048";
    process.env.NOTESMAX_FILE_OFFER_TTL_MS = "1234";
    expect(maxFileBytes()).toBe(2048);
    expect(offerTtlMs()).toBe(1234);
    process.env.NOTESMAX_FILE_MAX_BYTES = "not-a-number";
    expect(maxFileBytes()).toBe(DEFAULT_MAX_FILE_BYTES);
  });
});

describe("auth gates", () => {
  test("file routes require device auth and local admin token", async () => {
    const paired = await pairPhone();
    const id = "11111111-1111-4111-8111-111111111111";
    expect((await fetch(`${baseUrl}/api/files/${id}`)).status).toBe(401);
    expect((await fetch(`${baseUrl}/api/files/${id}`, { headers: { Authorization: "Bearer wrong" } })).status).toBe(401);
    expect(
      (
        await fetch(`${baseUrl}/api/files?name=a.txt`, {
          method: "POST",
          body: "hello",
        })
      ).status,
    ).toBe(401);
    expect(
      (
        await fetch(`${baseUrl}/api/files/${id}`, {
          method: "DELETE",
          headers: phoneAuth(paired.deviceToken),
        })
      ).status,
    ).toBe(200);
    for (const headers of [{}, { ...localAuth, "x-notesmax-admin-token": "wrong" }]) {
      const res = await fetch(`${baseUrl}/local/files?name=a.txt`, {
        method: "POST",
        headers: { "Content-Type": "application/json", ...headers },
        body: "hello",
      });
      expect(res.status).toBe(401);
    }
    expect(filesModule.capabilities).toEqual(["files"]);
  });
});

describe("phone -> PC upload", () => {
  test("streams the body into incomingDir and emits file.received to the desktop", async () => {
    const paired = await pairPhone();
    const payload = new Uint8Array(70_000);
    for (let i = 0; i < payload.length; i++) payload[i] = i % 251;

    const desktopPoll = pollEvents("/local/events", localAuth, 2000);
    const res = await fetch(`${baseUrl}/api/files?name=photo.jpg&mime=image/jpeg`, {
      method: "POST",
      headers: { ...phoneAuth(paired.deviceToken), "Content-Type": "application/octet-stream" },
      body: payload,
    });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { id: string; name: string; size: number };
    expect(body.name).toBe("photo.jpg");
    expect(body.size).toBe(payload.byteLength);
    expect(body.id).toMatch(/^[0-9a-f-]{36}$/);

    const savedPath = join(incomingDir, "photo.jpg");
    expect(existsSync(savedPath)).toBe(true);
    expect(new Uint8Array(readFileSync(savedPath))).toEqual(payload);
    // No temp files left behind.
    expect(readdirSync(incomingDir)).toEqual(["photo.jpg"]);

    const polled = await desktopPoll;
    expect(polled.events).toHaveLength(1);
    expect(polled.events[0]).toMatchObject({
      from: paired.deviceId,
      to: "desktop",
      type: "file.received",
      data: { id: body.id, name: "photo.jpg", path: savedPath, size: payload.byteLength },
    });
  });

  test("sanitizes the incoming name and suffixes collisions", async () => {
    const paired = await pairPhone();
    const upload = (rawName: string, content: string) =>
      fetch(`${baseUrl}/api/files?name=${encodeURIComponent(rawName)}&mime=text/plain`, {
        method: "POST",
        headers: phoneAuth(paired.deviceToken),
        body: content,
      }).then((r) => r.json() as Promise<{ id: string; name: string; size: number }>);

    const first = await upload("../../etc/passwd", "one");
    expect(first.name).toBe("passwd");
    expect(readFileSync(join(incomingDir, "passwd"), "utf8")).toBe("one");

    const second = await upload("..\\nested\\passwd", "two");
    expect(second.name).toBe("passwd (2)");
    expect(readFileSync(join(incomingDir, "passwd (2)"), "utf8")).toBe("two");

    const third = await upload("passwd", "three");
    expect(third.name).toBe("passwd (3)");

    const dotted = await upload("notes.tar.gz", "a");
    expect(dotted.name).toBe("notes.tar.gz");
    const dotted2 = await upload("notes.tar.gz", "b");
    expect(dotted2.name).toBe("notes.tar (2).gz");

    const longName = await upload("z".repeat(300) + ".txt", "long");
    expect(Buffer.byteLength(longName.name, "utf8")).toBeLessThanOrEqual(180);
    expect(longName.name.endsWith(".txt")).toBe(true);
    // Everything landed inside incomingDir, nothing escaped to the parent.
    expect(existsSync(join(workDir, "passwd"))).toBe(false);
    const entries = readdirSync(incomingDir);
    expect(entries.length).toBe(6);
  });

  test("rejects uploads over the cap (declared length and chunked stream) and leaves no partial files", async () => {
    const paired = await pairPhone();
    process.env.NOTESMAX_FILE_MAX_BYTES = "1024";

    const declared = await fetch(`${baseUrl}/api/files?name=big.bin`, {
      method: "POST",
      headers: { ...phoneAuth(paired.deviceToken), "Content-Length": "2048" },
      body: "x".repeat(2048),
    });
    expect(declared.status).toBe(413);

    // Chunked body without a Content-Length: the streaming cap must catch it.
    const chunked = new ReadableStream<Uint8Array>({
      start(controller) {
        for (let i = 0; i < 4; i++) controller.enqueue(new Uint8Array(512).fill(65));
        controller.close();
      },
    });
    const streamed = await fetch(`${baseUrl}/api/files?name=chunked.bin`, {
      method: "POST",
      headers: phoneAuth(paired.deviceToken),
      body: chunked,
    });
    expect(streamed.status).toBe(413);

    expect(existsSync(incomingDir) ? readdirSync(incomingDir) : []).toEqual([]);

    // Exactly at the cap is accepted.
    const atCap = await fetch(`${baseUrl}/api/files?name=ok.bin`, {
      method: "POST",
      headers: phoneAuth(paired.deviceToken),
      body: "y".repeat(1024),
    });
    expect(atCap.status).toBe(200);
    expect(readFileSync(join(incomingDir, "ok.bin"), "utf8")).toBe("y".repeat(1024));
    expect(activeUploadCount(join(workDir, "vault", ".notesmax-sync"))).toBe(0);
  });

  test("refuses a symlinked incomingDir and creates a missing one", async () => {
    const paired = await pairPhone();
    const realDir = join(workDir, "real");
    mkdirSync(realDir, { recursive: true });
    const linkDir = join(workDir, "linked-incoming");
    symlinkSync(realDir, linkDir);
    daemon?.stop();
    incomingDir = linkDir;
    startDaemon();

    const pairedIndex = JSON.parse(readFileSync(join(workDir, "vault", ".notesmax-sync", "devices.json"), "utf8")) as Array<{ id: string }>;
    expect(pairedIndex.length).toBe(1);
    const res = await fetch(`${baseUrl}/api/files?name=escape.txt`, {
      method: "POST",
      headers: phoneAuth(paired.deviceToken),
      body: "should not land",
    });
    expect(res.status).toBe(409);
    expect(readdirSync(realDir)).toEqual([]);

    // A missing incomingDir is created on demand.
    daemon?.stop();
    incomingDir = join(workDir, "brand", "new", "dir");
    startDaemon();
    const ok = await fetch(`${baseUrl}/api/files?name=first.txt`, {
      method: "POST",
      headers: phoneAuth(paired.deviceToken),
      body: "created",
    });
    expect(ok.status).toBe(200);
    expect(readFileSync(join(incomingDir, "first.txt"), "utf8")).toBe("created");
  });

  test("limits each device to four concurrent uploads", async () => {
    const paired = await pairPhone();
    const metaDir = join(workDir, "vault", ".notesmax-sync");
    const releases: Array<() => void> = [];
    const inFlight: Array<Promise<Response>> = [];
    for (let i = 0; i < 4; i++) {
      const body = new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(new TextEncoder().encode(`part-${i}`));
          releases.push(() => controller.close());
        },
      });
      inFlight.push(
        fetch(`${baseUrl}/api/files?name=slow-${i}.txt`, {
          method: "POST",
          headers: phoneAuth(paired.deviceToken),
          body,
        }),
      );
    }
    const deadline = Date.now() + 3000;
    while (activeUploadCount(metaDir, paired.deviceId) < 4 && Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 10));
    }
    expect(activeUploadCount(metaDir, paired.deviceId)).toBe(4);

    const fifth = await fetch(`${baseUrl}/api/files?name=fifth.txt`, {
      method: "POST",
      headers: phoneAuth(paired.deviceToken),
      body: "over the limit",
    });
    expect(fifth.status).toBe(429);

    for (const release of releases) release();
    const results = await Promise.all(inFlight);
    expect(results.map((r) => r.status)).toEqual([200, 200, 200, 200]);
    expect(activeUploadCount(metaDir, paired.deviceId)).toBe(0);

    const after = await fetch(`${baseUrl}/api/files?name=after.txt`, {
      method: "POST",
      headers: phoneAuth(paired.deviceToken),
      body: "ok",
    });
    expect(after.status).toBe(200);
  });
});

describe("PC -> phone offer", () => {
  test("streams to the outbox, offers to the device, and serves one download", async () => {
    const phone = await pairPhone();
    const other = await pairPhone("Tablet");
    const payload = "notesmex file offer payload\n".repeat(100);

    const offerRes = await fetch(
      `${baseUrl}/local/files?name=${encodeURIComponent("Report 2026.pdf")}&mime=application/pdf&deviceId=${phone.deviceId}`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json", ...localAuth },
        body: payload,
      },
    );
    expect(offerRes.status).toBe(200);
    const offer = (await offerRes.json()) as {
      id: string;
      name: string;
      size: number;
      mime: string;
      expiresAtMs: number;
      deviceId: string;
    };
    expect(offer.name).toBe("Report 2026.pdf");
    expect(offer.mime).toBe("application/pdf");
    expect(offer.size).toBe(Buffer.byteLength(payload));
    expect(offer.deviceId).toBe(phone.deviceId);
    const ttl = offer.expiresAtMs - Date.now();
    expect(ttl).toBeGreaterThan(DEFAULT_OFFER_TTL_MS - 60_000);
    expect(ttl).toBeLessThanOrEqual(DEFAULT_OFFER_TTL_MS);

    const outboxFile = join(workDir, "vault", ".notesmax-sync", "outbox", offer.id, "Report 2026.pdf");
    expect(readFileSync(outboxFile, "utf8")).toBe(payload);

    const phoneEvents = await pollEvents("/api/events", phoneAuth(phone.deviceToken), 2000);
    expect(phoneEvents.events).toHaveLength(1);
    expect(phoneEvents.events[0]).toMatchObject({
      from: "desktop",
      to: phone.deviceId,
      type: "file.offer",
      data: { id: offer.id, name: "Report 2026.pdf", size: offer.size, mime: "application/pdf", expiresAtMs: offer.expiresAtMs },
    });

    // Another paired device is not offered the file and cannot fetch it.
    const otherEvents = await pollEvents("/api/events", phoneAuth(other.deviceToken), 50);
    expect(otherEvents.events).toEqual([]);
    const stolen = await fetch(`${baseUrl}/api/files/${offer.id}`, { headers: phoneAuth(other.deviceToken) });
    expect(stolen.status).toBe(404);

    // Owner downloads it.
    const download = await fetch(`${baseUrl}/api/files/${offer.id}`, { headers: phoneAuth(phone.deviceToken) });
    expect(download.status).toBe(200);
    expect(download.headers.get("content-type")).toBe("application/pdf");
    expect(download.headers.get("content-length")).toBe(String(Buffer.byteLength(payload)));
    expect(download.headers.get("x-notesmex-name")).toBe("Report 2026.pdf");
    expect(await download.text()).toBe(payload);
    // The consumed entry's outbox directory is cleaned up shortly after.
    for (let i = 0; i < 100; i++) {
      if (!existsSync(outboxFile)) break;
      await new Promise((r) => setTimeout(r, 10));
    }
    expect(existsSync(outboxFile)).toBe(false);

    const second = await fetch(`${baseUrl}/api/files/${offer.id}`, { headers: phoneAuth(phone.deviceToken) });
    expect(second.status).toBe(404);

    // DELETE is an idempotent confirmation.
    const del = await fetch(`${baseUrl}/api/files/${offer.id}`, {
      method: "DELETE",
      headers: phoneAuth(phone.deviceToken),
    });
    expect(del.status).toBe(200);
    expect(await del.json()).toEqual({ ok: true, removed: false });
  });

  test("DELETE removes a pending offer and its outbox directory", async () => {
    const phone = await pairPhone();
    const offerRes = await fetch(`${baseUrl}/local/files?name=data.bin&mime=application/x-bogus%20extra`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: new Uint8Array([1, 2, 3, 4]),
    });
    expect(offerRes.status).toBe(200);
    const offer = (await offerRes.json()) as { id: string; mime: string };
    expect(offer.mime).toBe("application/octet-stream");
    const dir = join(workDir, "vault", ".notesmax-sync", "outbox", offer.id);
    expect(existsSync(dir)).toBe(true);

    const del = await fetch(`${baseUrl}/api/files/${offer.id}`, {
      method: "DELETE",
      headers: phoneAuth(phone.deviceToken),
    });
    expect(del.status).toBe(200);
    expect(await del.json()).toEqual({ ok: true, removed: true });
    expect(existsSync(dir)).toBe(false);
    const after = await fetch(`${baseUrl}/api/files/${offer.id}`, { headers: phoneAuth(phone.deviceToken) });
    expect(after.status).toBe(404);

    // Non-ASCII names are percent-encoded in the X-Notesmex-Name header.
    const unicodeOffer = (await (
      await fetch(`${baseUrl}/local/files?name=${encodeURIComponent("résumé 日本.pdf")}`, {
        method: "POST",
        headers: { "Content-Type": "application/json", ...localAuth },
        body: "unicode",
      })
    ).json()) as { id: string; name: string };
    expect(unicodeOffer.name).toBe("résumé 日本.pdf");
    const unicodeRes = await fetch(`${baseUrl}/api/files/${unicodeOffer.id}`, {
      headers: phoneAuth(phone.deviceToken),
    });
    expect(unicodeRes.headers.get("x-notesmex-name")).toBe(encodeURIComponent("résumé 日本.pdf"));
    expect(await unicodeRes.text()).toBe("unicode");

    // Malformed ids are rejected without touching the filesystem.
    expect(
      (await fetch(`${baseUrl}/api/files/not-a-uuid`, { headers: phoneAuth(phone.deviceToken) })).status,
    ).toBe(404);
    expect(
      (
        await fetch(`${baseUrl}/api/files/..%2F..%2Fetc%2Fpasswd`, {
          method: "DELETE",
          headers: phoneAuth(phone.deviceToken),
        })
      ).status,
    ).toBe(404);
  });

  test("offers expire after the TTL and answer 404", async () => {
    const phone = await pairPhone();
    process.env.NOTESMAX_FILE_OFFER_TTL_MS = "60";
    const offerRes = await fetch(`${baseUrl}/local/files?name=short.txt`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: "expires soon",
    });
    expect(offerRes.status).toBe(200);
    const offer = (await offerRes.json()) as { id: string };
    const early = await fetch(`${baseUrl}/api/files/${offer.id}`, { headers: phoneAuth(phone.deviceToken) });
    expect(early.status).toBe(200);
    expect(await early.text()).toBe("expires soon");
    // (First download already consumed it; create a second for the expiry path.)
    const offer2 = (await (
      await fetch(`${baseUrl}/local/files?name=short2.txt`, {
        method: "POST",
        headers: { "Content-Type": "application/json", ...localAuth },
        body: "expires too",
      })
    ).json()) as { id: string };
    await new Promise((r) => setTimeout(r, 120));
    const expired = await fetch(`${baseUrl}/api/files/${offer2.id}`, { headers: phoneAuth(phone.deviceToken) });
    expect(expired.status).toBe(404);
    const outbox = join(workDir, "vault", ".notesmax-sync", "outbox");
    expect(readdirSync(outbox).filter((n) => n === offer2.id)).toEqual([]);
  });

  test("local offer validates device selection and size cap", async () => {
    process.env.NOTESMAX_FILE_MAX_BYTES = "64";
    const noDevice = await fetch(`${baseUrl}/local/files?name=a.txt`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: "hi",
    });
    expect(noDevice.status).toBe(409);

    await pairPhone("One");
    const unknown = await fetch(`${baseUrl}/local/files?name=a.txt&deviceId=nope`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: "hi",
    });
    expect(unknown.status).toBe(404);

    const second = await pairPhone("Two");
    const ambiguous = await fetch(`${baseUrl}/local/files?name=a.txt`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: "hi",
    });
    expect(ambiguous.status).toBe(400);

    const tooBig = await fetch(`${baseUrl}/local/files?name=big.bin&deviceId=${second.deviceId}`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: "q".repeat(128),
    });
    expect(tooBig.status).toBe(413);
    const outbox = join(workDir, "vault", ".notesmax-sync", "outbox");
    expect(existsSync(outbox) ? readdirSync(outbox) : []).toEqual([]);
  });

  test("outbox entries survive a daemon restart and expire on load when stale", async () => {
    const phone = await pairPhone();
    const offerRes = await fetch(`${baseUrl}/local/files?name=persist.txt`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: "still here",
    });
    const offer = (await offerRes.json()) as { id: string };
    daemon?.stop();
    startDaemon();
    const res = await fetch(`${baseUrl}/api/files/${offer.id}`, { headers: phoneAuth(phone.deviceToken) });
    expect(res.status).toBe(200);
    expect(await res.text()).toBe("still here");

    // Hand-craft a stale entry on disk; it must be swept rather than served.
    const staleId = "22222222-2222-4222-8222-222222222222";
    const staleDir = join(workDir, "vault", ".notesmax-sync", "outbox", staleId);
    mkdirSync(staleDir, { recursive: true });
    writeFileSync(join(staleDir, "old.txt"), "gone", "utf8");
    writeFileSync(
      join(staleDir, ".meta.json"),
      JSON.stringify({ id: staleId, name: "old.txt", mime: "text/plain", size: 4, deviceId: phone.deviceId, createdAtMs: 1, expiresAtMs: 2 }),
      "utf8",
    );
    daemon?.stop();
    startDaemon();
    const stale = await fetch(`${baseUrl}/api/files/${staleId}`, { headers: phoneAuth(phone.deviceToken) });
    expect(stale.status).toBe(404);
    expect(existsSync(staleDir)).toBe(false);
  });
});
