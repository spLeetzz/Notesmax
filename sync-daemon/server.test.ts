import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { request as httpRequest } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createSyncDaemon } from "./server";

let workDir = "";
let daemon: ReturnType<typeof createSyncDaemon> | null = null;
let baseUrl = "";

beforeEach(() => {
  workDir = mkdtempSync(join(tmpdir(), "notesmax-sync-test-"));
  const confPath = join(workDir, "notesmax.conf");
  writeFileSync(
    confPath,
    "[ai]\nenabled=true\nbaseUrl=https://api.subq.ai/v1\napiKey=sk-test-secret\nmodel=subq-savant-1.4\n",
    "utf8",
  );
  daemon = createSyncDaemon({
    vaultDir: join(workDir, "vault"),
    port: 0,
    host: "127.0.0.1",
    notesmaxConfPath: confPath,
    enableSystemClipboard: false,
  });
  baseUrl = `http://127.0.0.1:${daemon.server.port}`;
});

afterEach(() => {
  daemon?.stop();
  daemon = null;
  if (workDir) rmSync(workDir, { recursive: true, force: true });
});

describe("notesmax sync daemon", () => {
  test("pairs via single-use QR token, syncs collections/pages/conflicts/deletions, and shares AI config", async () => {
    // 1. Desktop generates QR pairing payload
    const qrRes = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
    });
    expect(qrRes.status).toBe(200);
    const qrBody = (await qrRes.json()) as { payload: string; qrPngBase64: string | null };
    const parsedQr = JSON.parse(qrBody.payload) as { v: number; pairToken: string };
    expect(parsedQr.v).toBe(1);
    expect(parsedQr.pairToken.length).toBeGreaterThan(20);

    // 2. Unauthenticated vault access is rejected
    const unauth = await fetch(`${baseUrl}/api/vault`);
    expect(unauth.status).toBe(401);

    // 3. Phone pairs using QR token
    const pairRes = await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pairToken: parsedQr.pairToken, deviceName: "Pixel 9" }),
    });
    expect(pairRes.status).toBe(200);
    const paired = (await pairRes.json()) as {
      deviceId: string;
      deviceToken: string;
      aiConfig: { baseUrl: string; model: string; apiKey: string } | null;
    };
    expect(paired.deviceToken.length).toBeGreaterThan(30);
    // AI key sharing is opt-in on the desktop and off by default: a fresh
    // pairing must not receive the API key.
    expect(paired.aiConfig).toBeNull();

    // 4. Reusing same QR token fails (single-use)
    const replay = await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pairToken: parsedQr.pairToken, deviceName: "Attacker" }),
    });
    expect(replay.status).toBe(401);

    const authHeaders = {
      Authorization: `Bearer ${paired.deviceToken}`,
      "Content-Type": "application/json",
    };

    // 5. Create collection & page
    const colRes = await fetch(`${baseUrl}/api/collection`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ name: "Ideas" }),
    });
    expect(colRes.status).toBe(200);

    const put1 = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: authHeaders,
      body: JSON.stringify({ path: "Ideas/first.md", content: "# First\n\nHello from phone" }),
    });
    expect(put1.status).toBe(200);
    const p1 = (await put1.json()) as { sha256: string; conflict: boolean };
    expect(p1.conflict).toBe(false);

    // 6. Conflicting write with stale baseSha256 returns HTTP 409 with serverContent for Git-like resolution
    const putConflict = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: authHeaders,
      body: JSON.stringify({
        path: "Ideas/first.md",
        content: "# First\n\nConcurrent edit",
        baseSha256: "stale-sha-does-not-match",
      }),
    });
    expect(putConflict.status).toBe(409);
    const pConflict = (await putConflict.json()) as {
      conflict: boolean;
      serverContent: string;
      serverSha256: string;
    };
    expect(pConflict.conflict).toBe(true);
    expect(pConflict.serverContent).toBe("# First\n\nHello from phone");

    // 6b. Resolving conflict using serverSha256 succeeds cleanly
    const putResolved = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: authHeaders,
      body: JSON.stringify({
        path: "Ideas/first.md",
        content: "# First\n\nMerged both edits",
        baseSha256: pConflict.serverSha256,
      }),
    });
    expect(putResolved.status).toBe(200);

    // 6c. Manual LAN pairing with 6-character shortCode also works
    const qr2Res = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
    });
    const qr2 = (await qr2Res.json()) as { shortCode: string };
    expect(qr2.shortCode).toMatch(/^[A-Z0-9]{3}-[A-Z0-9]{3}$/);
    const lanPair = await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ shortCode: qr2.shortCode.toLowerCase(), deviceName: "LAN Phone" }),
    });
    expect(lanPair.status).toBe(200);

    // 6d. Opting in on desktop shares the AI key on the next pairing only.
    const shareRes = await fetch(`${baseUrl}/local/settings`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ shareAiOnPair: true }),
    });
    expect(shareRes.status).toBe(200);
    const qr3Res = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
    });
    const qr3 = (await qr3Res.json()) as { payload: string };
    const qr3Parsed = JSON.parse(qr3.payload) as { pairToken: string };
    const pair3 = await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pairToken: qr3Parsed.pairToken, deviceName: "Shared Phone" }),
    });
    expect(pair3.status).toBe(200);
    const paired3 = (await pair3.json()) as { aiConfig: { apiKey: string } | null };
    expect(paired3.aiConfig?.apiKey).toBe("sk-test-secret");
    await fetch(`${baseUrl}/local/settings`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ shareAiOnPair: false }),
    });

    // 7. Path traversal is rejected
    const badPath = await fetch(`${baseUrl}/api/page?path=../../etc/passwd`, {
      headers: authHeaders,
    });
    expect(badPath.status).toBe(400);

    // 8. Delete creates a tombstone in /api/vault
    const delRes = await fetch(`${baseUrl}/api/page?path=Ideas/first.md`, {
      method: "DELETE",
      headers: authHeaders,
    });
    expect(delRes.status).toBe(200);

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: authHeaders });
    const vault = (await vaultRes.json()) as {
      collections: string[];
      pages: Array<{ path: string }>;
      tombstones: Record<string, number>;
    };
    expect(vault.collections).toContain("Inbox");
    expect(vault.collections).toContain("Ideas");
    expect(vault.tombstones["Ideas/first.md"]).toBeGreaterThan(0);

    // 8b. Bidirectional clipboard sync supports both text and binary images (with sinceSha no-op)
    const putClipText = await fetch(`${baseUrl}/api/clipboard`, {
      method: "PUT",
      headers: authHeaders,
      body: JSON.stringify({ kind: "text", text: "copied from phone" }),
    });
    expect(putClipText.status).toBe(200);
    const clipTextMeta = (await putClipText.json()) as { sha256: string };

    const clipUnchanged = await fetch(
      `${baseUrl}/api/clipboard?sinceSha=${clipTextMeta.sha256}`,
      { headers: authHeaders },
    );
    expect(((await clipUnchanged.json()) as { changed: boolean }).changed).toBe(false);

    const tinyPngBase64 =
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    const putClipImg = await fetch(`${baseUrl}/api/clipboard`, {
      method: "PUT",
      headers: authHeaders,
      body: JSON.stringify({ kind: "image", mime: "image/png", dataBase64: tinyPngBase64 }),
    });
    expect(putClipImg.status).toBe(200);

    const getClipImg = await fetch(`${baseUrl}/api/clipboard`, { headers: authHeaders });
    const imgResp = (await getClipImg.json()) as {
      changed: boolean;
      item: { kind: string; mime: string; dataBase64: string };
    };
    expect(imgResp.changed).toBe(true);
    expect(imgResp.item.kind).toBe("image");
    expect(imgResp.item.mime).toBe("image/png");
    expect(imgResp.item.dataBase64).toBe(tinyPngBase64);

    // 9. Revoking the device immediately invalidates its token
    const revRes = await fetch(`${baseUrl}/local/devices/${paired.deviceId}`, {
      method: "DELETE",
    });
    expect(revRes.status).toBe(200);
    const afterRevoke = await fetch(`${baseUrl}/api/ping`, { headers: authHeaders });
    expect(afterRevoke.status).toBe(401);
  });

  test("version store: overwrite/delete keep history and restore recreates pages", async () => {
    const qrRes = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
    });
    const qrBody = (await qrRes.json()) as { payload: string };
    const parsedQr = JSON.parse(qrBody.payload) as { pairToken: string };
    const pairRes = await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pairToken: parsedQr.pairToken, deviceName: "History Phone" }),
    });
    expect(pairRes.status).toBe(200);
    const paired = (await pairRes.json()) as { deviceToken: string };
    const authHeaders = {
      Authorization: `Bearer ${paired.deviceToken}`,
      "Content-Type": "application/json",
    };
    const pagePath = "Ideas/hist.md";
    const encPath = encodeURIComponent(pagePath);
    const putPage = async (content: string, baseSha256?: string) => {
      const res = await fetch(`${baseUrl}/api/page`, {
        method: "PUT",
        headers: authHeaders,
        body: JSON.stringify({ path: pagePath, content, ...(baseSha256 ? { baseSha256 } : {}) }),
      });
      return { status: res.status, body: (await res.json()) as { sha256?: string; conflict?: boolean } };
    };
    const getHistory = async () => {
      const res = await fetch(`${baseUrl}/api/page/history?path=${encPath}`, { headers: authHeaders });
      return (await res.json()) as {
        versions: Array<{ id: string; sha256: string; sizeBytes: number }>;
      };
    };
    const getPage = async () => {
      const res = await fetch(`${baseUrl}/api/page?path=${encPath}`, { headers: authHeaders });
      return { status: res.status, body: (await res.json()) as { content?: string; sha256?: string } };
    };

    // Unauthenticated history access is rejected
    expect((await fetch(`${baseUrl}/api/page/history?path=${encPath}`)).status).toBe(401);

    const v1 = await putPage("# Hist\n\nversion one");
    expect(v1.status).toBe(200);
    // First creation stores no version.
    expect((await getHistory()).versions.length).toBe(0);

    const v2 = await putPage("# Hist\n\nversion two", v1.body.sha256);
    expect(v2.status).toBe(200);
    // Overwrite stored version one.
    const hist1 = await getHistory();
    expect(hist1.versions.length).toBe(1);
    expect(hist1.versions[0].sha256).toBe(v1.body.sha256);
    expect(hist1.versions[0].id).toMatch(/^\d+-[0-9a-f]{64}$/);

    // Restore with a stale baseSha256 conflicts (409), mirroring PUT.
    const staleRestore = await fetch(`${baseUrl}/api/page/restore`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ path: pagePath, versionId: hist1.versions[0].id, baseSha256: "stale" }),
    });
    expect(staleRestore.status).toBe(409);

    // Restore with correct baseSha256 brings version one back.
    const restore1 = await fetch(`${baseUrl}/api/page/restore`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        path: pagePath,
        versionId: hist1.versions[0].id,
        baseSha256: v2.body.sha256,
      }),
    });
    expect(restore1.status).toBe(200);
    const afterRestore = await getPage();
    expect(afterRestore.body.content).toBe("# Hist\n\nversion one");

    // Unknown version id is a 404.
    const missing = await fetch(`${baseUrl}/api/page/restore`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ path: pagePath, versionId: `999-${"0".repeat(64)}`, baseSha256: "" }),
    });
    expect(missing.status).toBe(404);

    // Delete keeps history; restoring the newest version recreates the page.
    const delRes = await fetch(`${baseUrl}/api/page?path=${encPath}`, {
      method: "DELETE",
      headers: authHeaders,
    });
    expect(delRes.status).toBe(200);
    expect((await getPage()).status).toBe(404);
    const histAfterDelete = await getHistory();
    expect(histAfterDelete.versions.length).toBeGreaterThanOrEqual(2);

    const newest = histAfterDelete.versions[0];
    const restoreDeleted = await fetch(`${baseUrl}/api/page/restore`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ path: pagePath, versionId: newest.id, baseSha256: "" }),
    });
    expect(restoreDeleted.status).toBe(200);
    const recreated = await getPage();
    expect(recreated.status).toBe(200);
    expect(recreated.body.sha256).toBe(newest.sha256);
  });

  // ---- Round-5 additions: reconciler/ETag, lockout/one-shot/caps, local
  // guards, rename CAS, clipboard TTL/persistence, history thinning. ----

  async function pairDevice(name: string) {
    const qrRes = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
    });
    expect(qrRes.status).toBe(200);
    const qrBody = (await qrRes.json()) as { payload: string };
    const { pairToken } = JSON.parse(qrBody.payload) as { pairToken: string };
    const pairRes = await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pairToken, deviceName: name }),
    });
    expect(pairRes.status).toBe(200);
    return (await pairRes.json()) as {
      deviceId: string;
      deviceToken: string;
      aiConfig: { apiKey: string } | null;
    };
  }

  function rawHttp(
    method: string,
    path: string,
    headers: Record<string, string>,
    body?: string,
  ): Promise<{ status: number; text: string }> {
    const port = Number(new URL(baseUrl).port);
    return new Promise((resolvePromise, rejectPromise) => {
      const req = httpRequest({ host: "127.0.0.1", port, method, path, headers }, (res) => {
        const chunks: Buffer[] = [];
        res.on("data", (c: Buffer) => chunks.push(c));
        res.on("end", () =>
          resolvePromise({ status: res.statusCode ?? 0, text: Buffer.concat(chunks).toString("utf8") }),
        );
      });
      req.on("error", rejectPromise);
      if (body !== undefined) req.write(body);
      req.end();
    });
  }

  async function waitFor(pred: () => Promise<boolean>, timeoutMs = 5000): Promise<boolean> {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      if (await pred()) return true;
      await new Promise((r) => setTimeout(r, 50));
    }
    return pred();
  }

  function restartDaemon(reconcileEnv?: string) {
    daemon?.stop();
    if (reconcileEnv === undefined) delete process.env.NOTESMAX_RECONCILE_MS;
    else process.env.NOTESMAX_RECONCILE_MS = reconcileEnv;
    daemon = createSyncDaemon({
      vaultDir: join(workDir, "vault"),
      port: 0,
      host: "127.0.0.1",
      notesmaxConfPath: join(workDir, "notesmax.conf"),
      enableSystemClipboard: false,
    });
    baseUrl = `http://127.0.0.1:${daemon.server.port}`;
  }

  test("reconciler adopts disk edits/deletes and ETag gates /api/vault", async () => {
    restartDaemon("50");
    try {
      const paired = await pairDevice("ETag Phone");
      const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
      const pagePath = "Ideas/etag.md";
      const filePath = join(workDir, "vault", "Ideas", "etag.md");

      const put = await fetch(`${baseUrl}/api/page`, {
        method: "PUT",
        headers: auth,
        body: JSON.stringify({ path: pagePath, content: "version one" }),
      });
      expect(put.status).toBe(200);

      const vault1 = await fetch(`${baseUrl}/api/vault`, { headers: auth });
      expect(vault1.status).toBe(200);
      const etag1 = vault1.headers.get("etag");
      expect(etag1).toBeTruthy();

      const cached = await fetch(`${baseUrl}/api/vault`, {
        headers: { ...auth, "If-None-Match": etag1 as string },
      });
      expect(cached.status).toBe(304);
      expect(await cached.text()).toBe("");

      // External edit on disk is adopted by the periodic reconciler and the
      // previous content is snapshotted into history.
      writeFileSync(filePath, "version two", "utf8");
      const adopted = await waitFor(async () => {
        const res = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(pagePath)}`, {
          headers: auth,
        });
        const body = (await res.json()) as { content?: string };
        return res.status === 200 && body.content === "version two";
      });
      expect(adopted).toBe(true);
      // The reconciler snapshots the current (post-edit) disk bytes on its
      // pass; poll for the version rather than racing the interval.
      const snapshotted = await waitFor(async () => {
        const hist = await fetch(
          `${baseUrl}/api/page/history?path=${encodeURIComponent(pagePath)}`,
          { headers: auth },
        );
        const histBody = (await hist.json()) as { versions: unknown[] };
        return histBody.versions.length >= 1;
      });
      expect(snapshotted).toBe(true);

      // The stale ETag no longer matches after the external change.
      const vault2 = await fetch(`${baseUrl}/api/vault`, {
        headers: { ...auth, "If-None-Match": etag1 as string },
      });
      expect(vault2.status).toBe(200);
      expect(vault2.headers.get("etag")).not.toBe(etag1);

      // External delete mints a tombstone.
      rmSync(filePath, { force: true });
      const tombstoned = await waitFor(async () => {
        const res = await fetch(`${baseUrl}/api/vault`, { headers: auth });
        const vault = (await res.json()) as { tombstones: Record<string, number> };
        return (vault.tombstones[pagePath] ?? 0) > 0;
      });
      expect(tombstoned).toBe(true);
    } finally {
      delete process.env.NOTESMAX_RECONCILE_MS;
    }
  });

  test("pair lockout, one-shot AI flag consumption, and fail-closed body caps", async () => {
    // One-shot: first pairing after opt-in receives the key; the server
    // itself consumes the flag (this test never resets it manually).
    const share = await fetch(`${baseUrl}/local/settings`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ shareAiOnPair: true }),
    });
    expect(share.status).toBe(200);
    const first = await pairDevice("OneShot");
    expect(first.aiConfig?.apiKey).toBe("sk-test-secret");
    const second = await pairDevice("Second");
    expect(second.aiConfig).toBeNull();

    // Chunked page PUT (no Content-Length) is rejected fail-closed.
    const chunked = await rawHttp(
      "PUT",
      "/api/page",
      { Authorization: `Bearer ${second.deviceToken}`, "Content-Type": "application/json" },
      JSON.stringify({ path: "Ideas/chunked.md", content: "chunked" }),
    );
    expect(chunked.status).toBe(413);

    // Oversize pair body with an explicit Content-Length is rejected.
    const oversize = await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pairToken: "x".repeat(9000), deviceName: "Big" }),
    });
    expect(oversize.status).toBe(413);

    // Lockout: five bad attempts lock the IP; even the correct token is
    // refused 429 inside the window.
    const qrRes = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
    });
    const qrBody = (await qrRes.json()) as { payload: string };
    const { pairToken } = JSON.parse(qrBody.payload) as { pairToken: string };
    for (let i = 0; i < 5; i++) {
      const bad = await fetch(`${baseUrl}/api/pair`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ pairToken: "wrong-token-value", deviceName: "Guess" }),
      });
      expect(bad.status).toBe(401);
    }
    const locked = await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pairToken, deviceName: "Real Phone" }),
    });
    expect(locked.status).toBe(429);
  });

  test("/local guards reject browser-style attacks", async () => {
    const badHost = await rawHttp("GET", "/local/status", { host: "evil.example" });
    expect(badHost.status).toBe(403);

    const crossSite = await rawHttp("GET", "/local/status", {
      Origin: "https://evil.example",
      "Sec-Fetch-Site": "cross-site",
    });
    expect(crossSite.status).toBe(403);

    const badType = await rawHttp(
      "POST",
      "/local/pair-qr",
      { "Content-Type": "text/plain" },
      "{}",
    );
    expect(badType.status).toBe(403);

    const ok = await rawHttp("GET", "/local/status", {});
    expect(ok.status).toBe(200);
  });

  test("page rename checks target and source CAS and carries history", async () => {
    const paired = await pairDevice("Rename Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const putPage = async (path: string, content: string) => {
      const res = await fetch(`${baseUrl}/api/page`, {
        method: "PUT",
        headers: auth,
        body: JSON.stringify({ path, content }),
      });
      expect(res.status).toBe(200);
      return (await res.json()) as { sha256: string };
    };
    const shaA = (await putPage("Inbox/a.md", "alpha")).sha256;
    await putPage("Inbox/b.md", "beta");

    const rename = async (body: Record<string, unknown>) => {
      const res = await fetch(`${baseUrl}/api/page/rename`, {
        method: "POST",
        headers: auth,
        body: JSON.stringify(body),
      });
      return { status: res.status, body: (await res.json()) as Record<string, unknown> };
    };

    // Onto an existing target without force/base: 409 in PUT shape.
    const ontoExisting = await rename({ from: "Inbox/a.md", to: "Inbox/b.md" });
    expect(ontoExisting.status).toBe(409);
    expect(ontoExisting.body.conflict).toBe(true);

    // Stale source CAS: 409 naming the source path.
    const staleFrom = await rename({ from: "Inbox/a.md", to: "Inbox/c.md", fromSha256: "stale" });
    expect(staleFrom.status).toBe(409);
    expect(staleFrom.body.path).toBe("Inbox/a.md");

    // Correct source CAS renames; old path is tombstoned, history follows.
    const moved = await rename({ from: "Inbox/a.md", to: "Inbox/c.md", fromSha256: shaA });
    expect(moved.status).toBe(200);
    expect(moved.body.path).toBe("Inbox/c.md");

    const page = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent("Inbox/c.md")}`, {
      headers: auth,
    });
    expect(((await page.json()) as { content: string }).content).toBe("alpha");

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    const vault = (await vaultRes.json()) as { tombstones: Record<string, number> };
    expect(vault.tombstones["Inbox/a.md"]).toBeGreaterThan(0);

    const hist = await fetch(
      `${baseUrl}/api/page/history?path=${encodeURIComponent("Inbox/c.md")}`,
      { headers: auth },
    );
    expect(((await hist.json()) as { versions: unknown[] }).versions.length).toBeGreaterThanOrEqual(1);

    // DELETE with a stale baseSha256 conflicts and leaves the page intact.
    const staleDelete = await fetch(
      `${baseUrl}/api/page?path=${encodeURIComponent("Inbox/c.md")}`,
      {
        method: "DELETE",
        headers: auth,
        body: JSON.stringify({ baseSha256: "stale" }),
      },
    );
    expect(staleDelete.status).toBe(409);
    const stillThere = await fetch(
      `${baseUrl}/api/page?path=${encodeURIComponent("Inbox/c.md")}`,
      { headers: auth },
    );
    expect(stillThere.status).toBe(200);
  });

  test("clipboard persistence survives restart, expires by TTL, skips sensitive at rest", async () => {
    const paired = await pairDevice("Clip Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const clipPath = join(workDir, "vault", ".notesmax-sync", "clipboard.json");

    // Sensitive-shaped text syncs live but is never persisted to disk.
    const sensitive = await fetch(`${baseUrl}/api/clipboard`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({
        kind: "text",
        text: "password: hunter2-super-secret-token-0123456789abcdef",
      }),
    });
    expect(sensitive.status).toBe(200);
    expect(existsSync(clipPath) && readFileSync(clipPath, "utf8").includes("hunter2")).toBe(false);

    // Benign text persists.
    const benign = await fetch(`${baseUrl}/api/clipboard`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ kind: "text", text: "benign clip text" }),
    });
    expect(benign.status).toBe(200);
    expect(existsSync(clipPath)).toBe(true);

    // Expire the persisted clip, then restart: it must not be adopted and
    // the stale file is scrubbed.
    const stored = JSON.parse(readFileSync(clipPath, "utf8")) as Record<string, unknown>;
    stored.updatedAtMs = Date.now() - 2 * 3600_000;
    writeFileSync(clipPath, JSON.stringify(stored), "utf8");
    restartDaemon("0");
    const afterRestart = await fetch(`${baseUrl}/api/clipboard`, { headers: auth });
    const afterBody = (await afterRestart.json()) as { changed: boolean; item?: unknown };
    expect(afterBody.changed === false || afterBody.item == null).toBe(true);
    expect(existsSync(clipPath)).toBe(false);

    // A fresh benign clip persists across another restart (same token:
    // devices.json is in the vault meta dir and survives).
    const benign2 = await fetch(`${baseUrl}/api/clipboard`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ kind: "text", text: "roundtrip clip" }),
    });
    expect(benign2.status).toBe(200);
    restartDaemon("0");
    const roundtrip = await fetch(`${baseUrl}/api/clipboard`, { headers: auth });
    const rtBody = (await roundtrip.json()) as { changed: boolean; item?: { text?: string } };
    expect(rtBody.changed).toBe(true);
    expect(rtBody.item?.text).toBe("roundtrip clip");
  });

  test("history thinning keeps the newest 10 versions", async () => {
    const paired = await pairDevice("Thin Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const pagePath = "Ideas/thin.md";
    let sha: string | undefined;
    for (let i = 0; i < 16; i++) {
      const res = await fetch(`${baseUrl}/api/page`, {
        method: "PUT",
        headers: auth,
        body: JSON.stringify({
          path: pagePath,
          content: `revision ${i}`,
          ...(sha ? { baseSha256: sha } : {}),
        }),
      });
      expect(res.status).toBe(200);
      sha = ((await res.json()) as { sha256: string }).sha256;
    }
    const hist = await fetch(
      `${baseUrl}/api/page/history?path=${encodeURIComponent(pagePath)}`,
      { headers: auth },
    );
    const versions = ((await hist.json()) as { versions: unknown[] }).versions;
    expect(versions.length).toBe(10);
  });
});
