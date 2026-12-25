import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { request as httpRequest } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  certificateFingerprint,
  createSyncDaemon,
  normalizeCertFingerprint,
} from "./server";

// The legacy routing/auth suites run in explicit plaintext mode (the old
// default); the TLS suite below clears this to exercise the pinned-HTTPS
// default that ships to users.
process.env.NOTESMAX_ALLOW_PLAINTEXT = "1";

let workDir = "";
let daemon: ReturnType<typeof createSyncDaemon> | null = null;
let baseUrl = "";
let localToken = "";
let localAuth: Record<string, string> = {};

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
  localToken = readFileSync(
    join(workDir, "vault", ".notesmax-sync", "local-admin.token"),
    "utf8",
  ).trim();
  localAuth = { "x-notesmax-admin-token": localToken };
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
      headers: { "Content-Type": "application/json", ...localAuth },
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
      headers: { "Content-Type": "application/json", ...localAuth },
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
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ shareAiOnPair: true }),
    });
    expect(shareRes.status).toBe(200);
    const qr3Res = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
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
      headers: { "Content-Type": "application/json", ...localAuth },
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
      headers: localAuth,
    });
    expect(revRes.status).toBe(200);
    const afterRevoke = await fetch(`${baseUrl}/api/ping`, { headers: authHeaders });
    expect(afterRevoke.status).toBe(401);
  });

  test("version store: overwrite/delete keep history and restore recreates pages", async () => {
    const qrRes = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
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
      headers: { "Content-Type": "application/json", ...localAuth },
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

      // Identity/content of the snapshot: the listed newest version must
      // be the post-edit "version two" bytes (the reconciler snapshots
      // current disk bytes, the opposite direction from PUT). Prove it
      // through the API: restore that version onto the page using the
      // page's current sha as baseSha256 and read the page back.
      const histAfterEdit = await fetch(
        `${baseUrl}/api/page/history?path=${encodeURIComponent(pagePath)}`,
        { headers: auth },
      );
      expect(histAfterEdit.status).toBe(200);
      const listedVersions = (
        (await histAfterEdit.json()) as { versions: Array<{ id: string; sha256: string }> }
      ).versions;
      expect(listedVersions.length).toBeGreaterThanOrEqual(1);
      const newestVersion = listedVersions[0];
      const versionTwoSha = createHash("sha256").update("version two", "utf8").digest("hex");
      expect(newestVersion.sha256).toBe(versionTwoSha);

      const currentPageRes = await fetch(
        `${baseUrl}/api/page?path=${encodeURIComponent(pagePath)}`,
        { headers: auth },
      );
      expect(currentPageRes.status).toBe(200);
      const currentPage = (await currentPageRes.json()) as { content: string; sha256: string };
      expect(currentPage.content).toBe("version two");
      const restoreSnap = await fetch(`${baseUrl}/api/page/restore`, {
        method: "POST",
        headers: auth,
        body: JSON.stringify({
          path: pagePath,
          versionId: newestVersion.id,
          baseSha256: currentPage.sha256,
        }),
      });
      expect(restoreSnap.status).toBe(200);
      const restoredPageRes = await fetch(
        `${baseUrl}/api/page?path=${encodeURIComponent(pagePath)}`,
        { headers: auth },
      );
      expect(restoredPageRes.status).toBe(200);
      const restoredPage = (await restoredPageRes.json()) as { content: string; sha256: string };
      expect(restoredPage.content).toBe("version two");
      expect(restoredPage.sha256).toBe(newestVersion.sha256);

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

  test("ETag vault (1): unchanged vault -> If-None-Match 304 with empty body", async () => {
    const paired = await pairDevice("ETag Unchanged Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };

    const vault = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(vault.status).toBe(200);
    const etag = vault.headers.get("etag");
    expect(etag).toMatch(/^W\/"[0-9a-f]{64}"$/);
    // Stale bound: clients must revalidate instead of serving a cached
    // copy for a max-age window, so a changed vault can never hide
    // behind a stale 200 cache entry.
    expect(vault.headers.get("cache-control")).toBe("private, must-revalidate");

    const cached = await fetch(`${baseUrl}/api/vault`, {
      headers: { ...auth, "If-None-Match": etag as string },
    });
    expect(cached.status).toBe(304);
    expect(cached.headers.get("etag")).toBe(etag);
    expect(await cached.text()).toBe("");
  });

  test("ETag vault (2): PUT page busts the stale ETag -> 200 with a new ETag", async () => {
    const paired = await pairDevice("ETag Put Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const pagePath = "Inbox/etag-put.md";

    const before = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(before.status).toBe(200);
    const staleEtag = before.headers.get("etag");
    expect(staleEtag).toBeTruthy();

    const put = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ path: pagePath, content: "etag put content" }),
    });
    expect(put.status).toBe(200);

    const after = await fetch(`${baseUrl}/api/vault`, {
      headers: { ...auth, "If-None-Match": staleEtag as string },
    });
    expect(after.status).toBe(200);
    const freshEtag = after.headers.get("etag");
    expect(freshEtag).toBeTruthy();
    expect(freshEtag).not.toBe(staleEtag);
    const afterBody = (await after.json()) as { pages: Array<{ path: string }> };
    expect(afterBody.pages.map((p) => p.path)).toContain(pagePath);

    // The fresh validator is the new bound: it 304s, the stale one does not.
    const recached = await fetch(`${baseUrl}/api/vault`, {
      headers: { ...auth, "If-None-Match": freshEtag as string },
    });
    expect(recached.status).toBe(304);
    expect(await recached.text()).toBe("");
  });

  test("ETag vault (3): tombstone-only DELETE busts the ETag -> 200, page list unchanged", async () => {
    const paired = await pairDevice("ETag Tombstone Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const pagePath = "Ideas/etag-tombstone-only.md";

    const before = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(before.status).toBe(200);
    const staleEtag = before.headers.get("etag");
    expect(staleEtag).toBeTruthy();
    const beforeBody = (await before.json()) as {
      pages: Array<{ path: string }>;
      tombstones: Record<string, number>;
    };
    expect(beforeBody.pages.map((p) => p.path)).not.toContain(pagePath);
    expect(beforeBody.tombstones[pagePath]).toBeUndefined();

    // Deleting an absent page mints only a tombstone: the page list is
    // untouched, so a pages-only ETag would wrongly keep answering 304.
    const del = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(pagePath)}`, {
      method: "DELETE",
      headers: auth,
    });
    expect(del.status).toBe(200);

    const after = await fetch(`${baseUrl}/api/vault`, {
      headers: { ...auth, "If-None-Match": staleEtag as string },
    });
    expect(after.status).toBe(200);
    expect(after.headers.get("etag")).not.toBe(staleEtag);
    const afterBody = (await after.json()) as {
      pages: Array<{ path: string }>;
      tombstones: Record<string, number>;
    };
    expect(afterBody.pages.map((p) => p.path).sort()).toEqual(
      beforeBody.pages.map((p) => p.path).sort(),
    );
    expect(afterBody.tombstones[pagePath]).toBeGreaterThan(0);
  });

  test("ETag vault (4): empty collection POST busts the ETag -> 200, page list unchanged", async () => {
    const paired = await pairDevice("ETag Collection Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const name = "ETagEmpty";

    const before = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(before.status).toBe(200);
    const staleEtag = before.headers.get("etag");
    expect(staleEtag).toBeTruthy();
    const beforeBody = (await before.json()) as {
      collections: string[];
      pages: Array<{ path: string }>;
    };
    expect(beforeBody.collections).not.toContain(name);

    // An empty collection changes no pages, so a pages-only ETag would
    // wrongly keep answering 304 to a client missing the new collection.
    const created = await fetch(`${baseUrl}/api/collection`, {
      method: "POST",
      headers: auth,
      body: JSON.stringify({ name }),
    });
    expect(created.status).toBe(200);
    expect(((await created.json()) as { ok: boolean }).ok).toBe(true);

    const after = await fetch(`${baseUrl}/api/vault`, {
      headers: { ...auth, "If-None-Match": staleEtag as string },
    });
    expect(after.status).toBe(200);
    expect(after.headers.get("etag")).not.toBe(staleEtag);
    const afterBody = (await after.json()) as {
      collections: string[];
      pages: Array<{ path: string }>;
    };
    expect(afterBody.collections).toContain(name);
    expect(afterBody.pages.map((p) => p.path).sort()).toEqual(
      beforeBody.pages.map((p) => p.path).sort(),
    );
  });

  test("pair lockout, one-shot AI flag consumption, and fail-closed body caps", async () => {
    // One-shot: first pairing after opt-in receives the key; the server
    // itself consumes the flag (this test never resets it manually).
    const share = await fetch(`${baseUrl}/local/settings`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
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
      headers: { "Content-Type": "application/json", ...localAuth },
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

    const ok = await rawHttp("GET", "/local/status", { ...localAuth });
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
    const versions = ((await hist.json()) as { versions: Array<{ sha256: string }> }).versions;
    expect(versions.length).toBe(10);
    // Identity, not just count: the first PUT stores no version, so the
    // 16 PUTs ("revision 0".."revision 15") version revisions 0..14 and
    // thinning keep the newest 10 of those, revisions 5..14. The daemon
    // hashes raw content bytes as utf8 sha256 (sha256Hex in server.ts).
    const shaOfRevision = (n: number) =>
      createHash("sha256").update(`revision ${n}`, "utf8").digest("hex");
    expect(versions[0].sha256).toBe(shaOfRevision(14));
    const keptShas = new Set(versions.map((v) => v.sha256));
    expect(keptShas.size).toBe(10);
    for (let i = 5; i < 15; i++) {
      expect(keptShas.has(shaOfRevision(i))).toBe(true);
    }
    for (let i = 0; i < 5; i++) {
      expect(keptShas.has(shaOfRevision(i))).toBe(false);
    }
  });

  test("tlsPartialConfigThrows: cert-only TLS config fails closed in createSyncDaemon", () => {
    const priorCert = process.env.NOTESMAX_TLS_CERT;
    const priorKey = process.env.NOTESMAX_TLS_KEY;
    process.env.NOTESMAX_TLS_CERT = join(workDir, "tls-cert.pem");
    delete process.env.NOTESMAX_TLS_KEY;
    try {
      // resolveTlsConfig() runs inside createSyncDaemon before any
      // mkdir/Bun.serve, so a partial config throws and nothing binds.
      expect(() =>
        createSyncDaemon({
          vaultDir: join(workDir, "vault-tls"),
          port: 0,
          host: "127.0.0.1",
          notesmaxConfPath: join(workDir, "notesmax.conf"),
          enableSystemClipboard: false,
        }),
      ).toThrow(/NOTESMAX_TLS_KEY/);
    } finally {
      if (priorCert === undefined) delete process.env.NOTESMAX_TLS_CERT;
      else process.env.NOTESMAX_TLS_CERT = priorCert;
      if (priorKey === undefined) delete process.env.NOTESMAX_TLS_KEY;
      else process.env.NOTESMAX_TLS_KEY = priorKey;
    }
  });

  test("renameForceOverwritesTargetAndVersionsIt: forced rename replaces target and versions its old bytes", async () => {
    const paired = await pairDevice("Force Rename Phone");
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
    const shaB = (await putPage("Inbox/b.md", "beta")).sha256;

    const renameRes = await fetch(`${baseUrl}/api/page/rename`, {
      method: "POST",
      headers: auth,
      body: JSON.stringify({ from: "Inbox/a.md", to: "Inbox/b.md", force: true }),
    });
    expect(renameRes.status).toBe(200);
    const renamed = (await renameRes.json()) as { path: string; sha256: string };
    expect(renamed.path).toBe("Inbox/b.md");
    expect(renamed.sha256).toBe(shaA);

    const page = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent("Inbox/b.md")}`, {
      headers: auth,
    });
    expect(page.status).toBe(200);
    expect(((await page.json()) as { content: string }).content).toBe("alpha");

    // The overwritten target bytes were version-stored under the target path.
    const hist = await fetch(
      `${baseUrl}/api/page/history?path=${encodeURIComponent("Inbox/b.md")}`,
      { headers: auth },
    );
    const versions = ((await hist.json()) as { versions: Array<{ sha256: string }> }).versions;
    expect(versions.length).toBeGreaterThanOrEqual(1);
    expect(versions.some((v) => v.sha256 === shaB)).toBe(true);
  });

  test("historyMaxAgePurgesOldVersions: versions older than max-age are purged on overwrite", async () => {
    const paired = await pairDevice("MaxAge Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const pagePath = "Ideas/old.md";
    const putPage = async (content: string, baseSha256?: string) => {
      const res = await fetch(`${baseUrl}/api/page`, {
        method: "PUT",
        headers: auth,
        body: JSON.stringify({ path: pagePath, content, ...(baseSha256 ? { baseSha256 } : {}) }),
      });
      return { status: res.status, body: (await res.json()) as { sha256?: string } };
    };

    const v1 = await putPage("# Old\n\nversion one");
    expect(v1.status).toBe(200);
    const v2 = await putPage("# Old\n\nversion two", v1.body.sha256);
    expect(v2.status).toBe(200);

    // Hand-write a 31-day-old version in the on-disk layout:
    // vault/.notesmax-sync/history/<sha1(relPath)>/<ms>-<sha256(content)>.md
    const oldContent = "# Old\n\nancient version";
    const oldSha = createHash("sha256").update(oldContent, "utf8").digest("hex");
    const dirHash = createHash("sha1").update(pagePath, "utf8").digest("hex");
    const historyDir = join(workDir, "vault", ".notesmax-sync", "history", dirHash);
    mkdirSync(historyDir, { recursive: true });
    const oldName = `${Date.now() - 31 * 24 * 60 * 60 * 1000}-${oldSha}.md`;
    writeFileSync(join(historyDir, oldName), oldContent, "utf8");
    expect(existsSync(join(historyDir, oldName))).toBe(true);

    // The next overwrite snapshots the outgoing version and runs pruneHistory.
    const v3 = await putPage("# Old\n\nversion three", v2.body.sha256);
    expect(v3.status).toBe(200);
    expect(readdirSync(historyDir)).not.toContain(oldName);

    // Positive survival via the API: the purge dropped only the ancient
    // entry; the fresh versions stored by the v1->v2 and v2->v3 overwrites
    // are still listed by content identity, and the ancient sha is gone.
    const histRes = await fetch(
      `${baseUrl}/api/page/history?path=${encodeURIComponent(pagePath)}`,
      { headers: auth },
    );
    expect(histRes.status).toBe(200);
    const listedShas = ((await histRes.json()) as { versions: Array<{ sha256: string }> }).versions.map(
      (v) => v.sha256,
    );
    const shaOfContent = (s: string) => createHash("sha256").update(s, "utf8").digest("hex");
    expect(listedShas).toContain(shaOfContent("# Old\n\nversion one"));
    expect(listedShas).toContain(shaOfContent("# Old\n\nversion two"));
    expect(listedShas).not.toContain(oldSha);
  });

  test("local admin token (a): no header -> 401 on pair-qr/settings/status, settings unchanged", async () => {
    const beforeRes = await fetch(`${baseUrl}/local/status`, { headers: localAuth });
    expect(beforeRes.status).toBe(200);
    const before = (await beforeRes.json()) as { shareAiOnPair: boolean };

    const statusRes = await fetch(`${baseUrl}/local/status`);
    expect(statusRes.status).toBe(401);

    const qrRes = await fetch(`${baseUrl}/local/pair-qr`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
    });
    expect(qrRes.status).toBe(401);

    const settingsRes = await fetch(`${baseUrl}/local/settings`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ shareAiOnPair: !before.shareAiOnPair }),
    });
    expect(settingsRes.status).toBe(401);

    const afterRes = await fetch(`${baseUrl}/local/status`, { headers: localAuth });
    expect(afterRes.status).toBe(200);
    const after = (await afterRes.json()) as { shareAiOnPair: boolean };
    expect(after.shareAiOnPair).toBe(before.shareAiOnPair);
  });

  test("local admin token (b): wrong token -> 401", async () => {
    const wrongToken = localToken === "0".repeat(64) ? "1".repeat(64) : "0".repeat(64);
    const wrongAuth = { "x-notesmax-admin-token": wrongToken };

    expect((await fetch(`${baseUrl}/local/status`, { headers: wrongAuth })).status).toBe(401);
    expect(
      (
        await fetch(`${baseUrl}/local/pair-qr`, {
          method: "POST",
          headers: { "Content-Type": "application/json", ...wrongAuth },
        })
      ).status,
    ).toBe(401);
    expect(
      (
        await fetch(`${baseUrl}/local/settings`, {
          method: "POST",
          headers: { "Content-Type": "application/json", ...wrongAuth },
          body: JSON.stringify({ shareAiOnPair: true }),
        })
      ).status,
    ).toBe(401);
    // Wrong length must also be 401 (not 500) via the timingSafeStringEqual length guard.
    expect(
      (await fetch(`${baseUrl}/local/status`, { headers: { "x-notesmax-admin-token": "short" } })).status,
    ).toBe(401);
  });

  test("local admin token (d): file is 64-hex 0600 and token absent from /local/status body", async () => {
    const tokenPath = join(workDir, "vault", ".notesmax-sync", "local-admin.token");
    expect(existsSync(tokenPath)).toBe(true);
    const fileToken = readFileSync(tokenPath, "utf8").trim();
    expect(fileToken).toMatch(/^[0-9a-f]{64}$/);
    expect(fileToken).toBe(localToken);
    expect(statSync(tokenPath).mode & 0o777).toBe(0o600);

    const statusRes = await fetch(`${baseUrl}/local/status`, { headers: localAuth });
    expect(statusRes.status).toBe(200);
    const statusText = await statusRes.text();
    expect(statusText).not.toContain(fileToken);
    expect(statusText).not.toContain(localToken);
  });

  test("local admin token (e): same token persists across restart", async () => {
    const tokenPath = join(workDir, "vault", ".notesmax-sync", "local-admin.token");
    const tokenBefore = readFileSync(tokenPath, "utf8").trim();
    expect(tokenBefore).toBe(localToken);
    restartDaemon("0");
    expect(readFileSync(tokenPath, "utf8").trim()).toBe(tokenBefore);
    const res = await fetch(`${baseUrl}/local/status`, {
      headers: { "x-notesmax-admin-token": tokenBefore },
    });
    expect(res.status).toBe(200);
  });

  test("local admin token (f): deleted token file + restart mints a new token, old -> 401", async () => {
    const tokenPath = join(workDir, "vault", ".notesmax-sync", "local-admin.token");
    const oldToken = localToken;
    rmSync(tokenPath, { force: true });
    restartDaemon("0");
    const newToken = readFileSync(tokenPath, "utf8").trim();
    expect(newToken).toMatch(/^[0-9a-f]{64}$/);
    expect(newToken).not.toBe(oldToken);
    expect(
      (await fetch(`${baseUrl}/local/status`, { headers: { "x-notesmax-admin-token": oldToken } })).status,
    ).toBe(401);
    expect(
      (await fetch(`${baseUrl}/local/status`, { headers: { "x-notesmax-admin-token": newToken } })).status,
    ).toBe(200);
  });

  test("local admin token corruptRegenerated: corrupt token file is replaced with a fresh 64-hex 0600 token", async () => {
    const tokenPath = join(workDir, "vault", ".notesmax-sync", "local-admin.token");
    // Seed the corrupt file on disk before the next daemon start, exactly
    // as a torn write would leave it, and prove the seed mode really is
    // 0644 (writeFileSync mode alone is umask-filtered on re-creation).
    daemon?.stop();
    daemon = null;
    rmSync(tokenPath, { force: true });
    writeFileSync(tokenPath, "x\n", { encoding: "utf8", mode: 0o644 });
    chmodSync(tokenPath, 0o644);
    expect(readFileSync(tokenPath, "utf8")).toBe("x\n");
    expect(statSync(tokenPath).mode & 0o777).toBe(0o644);
    restartDaemon("0");
    const newToken = readFileSync(tokenPath, "utf8").trim();
    expect(newToken).toMatch(/^[0-9a-f]{64}$/);
    expect(newToken).not.toBe("x");
    expect(statSync(tokenPath).mode & 0o777).toBe(0o600);
    const res = await fetch(`${baseUrl}/local/status`, {
      headers: { "x-notesmax-admin-token": newToken },
    });
    expect(res.status).toBe(200);
  });

  test("local admin token tokenPathSquattedThrows: token path as a directory fails closed (EISDIR)", async () => {
    const tokenPath = join(workDir, "vault", ".notesmax-sync", "local-admin.token");
    daemon?.stop();
    daemon = null;
    rmSync(tokenPath, { force: true });
    mkdirSync(tokenPath, { recursive: true });
    expect(statSync(tokenPath).isDirectory()).toBe(true);

    let created: ReturnType<typeof createSyncDaemon> | null = null;
    let thrown: unknown = null;
    try {
      created = createSyncDaemon({
        vaultDir: join(workDir, "vault"),
        port: 0,
        host: "127.0.0.1",
        notesmaxConfPath: join(workDir, "notesmax.conf"),
        enableSystemClipboard: false,
      });
    } catch (e) {
      thrown = e;
    }
    // Fail closed: startup throws the EISDIR read error (not ENOENT, so
    // the impl does not regenerate around it) and no server is returned.
    expect(created).toBeNull();
    expect((thrown as { code?: string })?.code).toBe("EISDIR");
    expect(statSync(tokenPath).isDirectory()).toBe(true);

    // Clear the squat and leave a valid daemon running for afterEach.
    rmSync(tokenPath, { recursive: true, force: true });
    restartDaemon("0");
    const restoredToken = readFileSync(tokenPath, "utf8").trim();
    expect(restoredToken).toMatch(/^[0-9a-f]{64}$/);
    const res = await fetch(`${baseUrl}/local/status`, {
      headers: { "x-notesmax-admin-token": restoredToken },
    });
    expect(res.status).toBe(200);
  });

  test("local admin token validAdoptedUnchanged: valid pre-seeded token is adopted byte-for-byte", async () => {
    const tokenPath = join(workDir, "vault", ".notesmax-sync", "local-admin.token");
    const validToken = "0123456789abcdef".repeat(4);
    const seeded = `${validToken}\n`;
    daemon?.stop();
    daemon = null;
    rmSync(tokenPath, { force: true });
    writeFileSync(tokenPath, seeded, { encoding: "utf8", mode: 0o600 });
    expect(readFileSync(tokenPath, "utf8")).toBe(seeded);
    restartDaemon("0");
    // Adopted, not regenerated: bytes are exactly the seeded ones.
    expect(readFileSync(tokenPath, "utf8")).toBe(seeded);
    const res = await fetch(`${baseUrl}/local/status`, {
      headers: { "x-notesmax-admin-token": validToken },
    });
    expect(res.status).toBe(200);
  });

  test("local page adopt (1): rename adopts disk-moved file (from missing, to exists)", async () => {
    const paired = await pairDevice("Adopt Rename Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const fromPath = "Inbox/adopt-from.md";
    const toPath = "Inbox/adopt-to.md";
    const content = "adopted rename content";

    const putRes = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ path: fromPath, content }),
    });
    expect(putRes.status).toBe(200);

    // Desktop already moved the file on disk before notifying the daemon.
    const fromAbs = join(workDir, "vault", "Inbox", "adopt-from.md");
    const toAbs = join(workDir, "vault", "Inbox", "adopt-to.md");
    rmSync(fromAbs, { force: true });
    writeFileSync(toAbs, content, "utf8");
    expect(existsSync(fromAbs)).toBe(false);
    expect(existsSync(toAbs)).toBe(true);

    const renameRes = await fetch(`${baseUrl}/local/page/rename`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ from: fromPath, to: toPath }),
    });
    expect(renameRes.status).toBe(200);
    const renamed = (await renameRes.json()) as {
      ok: boolean;
      adopted: boolean;
      path: string;
      sha256: string;
      conflict: boolean;
    };
    expect(renamed.ok).toBe(true);
    expect(renamed.adopted).toBe(true);
    expect(renamed.path).toBe(toPath);
    expect(renamed.conflict).toBe(false);
    expect(renamed.sha256).toBe(createHash("sha256").update(content, "utf8").digest("hex"));

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(vaultRes.status).toBe(200);
    const vault = (await vaultRes.json()) as {
      pages: Array<{ path: string }>;
      tombstones: Record<string, number>;
    };
    expect(vault.pages.map((p) => p.path)).toContain(toPath);
    expect(vault.pages.map((p) => p.path)).not.toContain(fromPath);
    expect(vault.tombstones[fromPath]).toBeGreaterThan(0);
  });

  test("local page adopt (2): rename both-exist without force -> 409 conflict, with force -> 200 content moved", async () => {
    const paired = await pairDevice("Local Rename Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const fromPath = "Inbox/local-rename-from.md";
    const toPath = "Inbox/local-rename-to.md";
    const fromContent = "local rename source";
    const toContent = "local rename target";

    const putPage = async (path: string, content: string) => {
      const res = await fetch(`${baseUrl}/api/page`, {
        method: "PUT",
        headers: auth,
        body: JSON.stringify({ path, content }),
      });
      expect(res.status).toBe(200);
      return (await res.json()) as { sha256: string };
    };
    const fromSha = (await putPage(fromPath, fromContent)).sha256;
    const toSha = (await putPage(toPath, toContent)).sha256;

    const renameLocal = async (body: Record<string, unknown>) => {
      const res = await fetch(`${baseUrl}/local/page/rename`, {
        method: "POST",
        headers: { "Content-Type": "application/json", ...localAuth },
        body: JSON.stringify(body),
      });
      return { status: res.status, body: (await res.json()) as Record<string, unknown> };
    };

    const conflict = await renameLocal({ from: fromPath, to: toPath });
    expect(conflict.status).toBe(409);
    expect(conflict.body.conflict).toBe(true);
    expect(conflict.body.path).toBe(toPath);
    expect(conflict.body.serverContent).toBe(toContent);
    expect(conflict.body.serverSha256).toBe(toSha);

    const forced = await renameLocal({ from: fromPath, to: toPath, force: true });
    expect(forced.status).toBe(200);
    expect(forced.body.ok).toBe(true);
    expect(forced.body.adopted).toBe(false);
    expect(forced.body.path).toBe(toPath);
    expect(forced.body.sha256).toBe(fromSha);

    const pageRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(toPath)}`, {
      headers: auth,
    });
    expect(pageRes.status).toBe(200);
    expect(((await pageRes.json()) as { content: string }).content).toBe(fromContent);
    const goneRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(fromPath)}`, {
      headers: auth,
    });
    expect(goneRes.status).toBe(404);
  });

  test("local page adopt (3): delete of disk-missing path -> 200 adopted + tombstone", async () => {
    const paired = await pairDevice("Adopt Delete Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const pagePath = "Inbox/adopt-delete.md";

    const putRes = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ path: pagePath, content: "adopted delete content" }),
    });
    expect(putRes.status).toBe(200);

    // Desktop already deleted the file on disk before notifying the daemon.
    const abs = join(workDir, "vault", "Inbox", "adopt-delete.md");
    rmSync(abs, { force: true });
    expect(existsSync(abs)).toBe(false);

    const deleteRes = await fetch(`${baseUrl}/local/page/delete`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ path: pagePath }),
    });
    expect(deleteRes.status).toBe(200);
    const deleted = (await deleteRes.json()) as { ok: boolean; adopted: boolean; path: string };
    expect(deleted.ok).toBe(true);
    expect(deleted.adopted).toBe(true);
    expect(deleted.path).toBe(pagePath);

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(vaultRes.status).toBe(200);
    const vault = (await vaultRes.json()) as {
      pages: Array<{ path: string }>;
      tombstones: Record<string, number>;
    };
    expect(vault.pages.map((p) => p.path)).not.toContain(pagePath);
    expect(vault.tombstones[pagePath]).toBeGreaterThan(0);
  });

  test("local page adopt (4): unauthenticated rename/delete -> 401, no side effect", async () => {
    const paired = await pairDevice("Locked Local Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const fromPath = "Inbox/locked-rename-from.md";
    const toPath = "Inbox/locked-rename-to.md";
    const content = "locked content";

    const putRes = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ path: fromPath, content }),
    });
    expect(putRes.status).toBe(200);

    const renameRes = await fetch(`${baseUrl}/local/page/rename`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ from: fromPath, to: toPath }),
    });
    expect(renameRes.status).toBe(401);

    const deleteRes = await fetch(`${baseUrl}/local/page/delete`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ path: fromPath }),
    });
    expect(deleteRes.status).toBe(401);

    const fromAbs = join(workDir, "vault", "Inbox", "locked-rename-from.md");
    const toAbs = join(workDir, "vault", "Inbox", "locked-rename-to.md");
    expect(existsSync(fromAbs)).toBe(true);
    expect(existsSync(toAbs)).toBe(false);
    const pageRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(fromPath)}`, {
      headers: auth,
    });
    expect(pageRes.status).toBe(200);
    expect(((await pageRes.json()) as { content: string }).content).toBe(content);
  });

  test("revokeAllDevicesRevokesEverything: POST /local/devices/revoke-all revokes every paired device", async () => {
    const first = await pairDevice("RevokeAll Phone One");
    const second = await pairDevice("RevokeAll Phone Two");
    const firstAuth = { Authorization: `Bearer ${first.deviceToken}`, "Content-Type": "application/json" };
    const secondAuth = { Authorization: `Bearer ${second.deviceToken}`, "Content-Type": "application/json" };

    expect((await fetch(`${baseUrl}/api/ping`, { headers: firstAuth })).status).toBe(200);
    expect((await fetch(`${baseUrl}/api/ping`, { headers: secondAuth })).status).toBe(200);

    // Unauthenticated revoke-all is rejected at the /local admin-token
    // gate (401, after the JSON content-type guard) and revokes nothing.
    const unauth = await fetch(`${baseUrl}/local/devices/revoke-all`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
    });
    expect(unauth.status).toBe(401);
    expect((await fetch(`${baseUrl}/api/ping`, { headers: firstAuth })).status).toBe(200);
    expect((await fetch(`${baseUrl}/api/ping`, { headers: secondAuth })).status).toBe(200);

    const revokeRes = await fetch(`${baseUrl}/local/devices/revoke-all`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
    });
    expect(revokeRes.status).toBe(200);
    expect(await revokeRes.json()).toEqual({ ok: true, removed: 2 });

    expect((await fetch(`${baseUrl}/api/ping`, { headers: firstAuth })).status).toBe(401);
    expect((await fetch(`${baseUrl}/api/ping`, { headers: secondAuth })).status).toBe(401);

    const statusRes = await fetch(`${baseUrl}/local/status`, { headers: localAuth });
    expect(statusRes.status).toBe(200);
    const status = (await statusRes.json()) as { pairedDevices: Array<{ id: string }> };
    expect(status.pairedDevices).toEqual([]);
  });

  test("local page adopt (5): rename both-missing -> 404 Page not found", async () => {
    const paired = await pairDevice("Adopt Missing Rename Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const fromPath = "Inbox/adopt-missing-from.md";
    const toPath = "Inbox/adopt-missing-to.md";

    // Neither source nor target exists on disk: no file to move or adopt.
    const fromAbs = join(workDir, "vault", "Inbox", "adopt-missing-from.md");
    const toAbs = join(workDir, "vault", "Inbox", "adopt-missing-to.md");
    expect(existsSync(fromAbs)).toBe(false);
    expect(existsSync(toAbs)).toBe(false);

    const renameRes = await fetch(`${baseUrl}/local/page/rename`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ from: fromPath, to: toPath }),
    });
    expect(renameRes.status).toBe(404);
    expect(await renameRes.json()).toEqual({ error: "Page not found" });

    expect(existsSync(fromAbs)).toBe(false);
    expect(existsSync(toAbs)).toBe(false);
    const pageRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(fromPath)}`, {
      headers: auth,
    });
    expect(pageRes.status).toBe(404);
  });

  test("local page adopt (6): delete of existing path -> 200 ok/path/deletedAtMs + tombstone + GET 404", async () => {
    const paired = await pairDevice("Local Delete Existing Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const pagePath = "Inbox/local-delete-existing.md";
    const content = "local delete existing content";

    const putRes = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ path: pagePath, content }),
    });
    expect(putRes.status).toBe(200);

    // The file exists on disk (unlike adopt (3)): the non-adopted branch.
    const abs = join(workDir, "vault", "Inbox", "local-delete-existing.md");
    expect(existsSync(abs)).toBe(true);

    const deleteRes = await fetch(`${baseUrl}/local/page/delete`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...localAuth },
      body: JSON.stringify({ path: pagePath }),
    });
    expect(deleteRes.status).toBe(200);
    const deleted = (await deleteRes.json()) as {
      ok: boolean;
      adopted?: boolean;
      path: string;
      deletedAtMs: number;
    };
    expect(deleted.ok).toBe(true);
    expect(deleted.adopted).toBeUndefined();
    expect(deleted.path).toBe(pagePath);
    expect(deleted.deletedAtMs).toBeGreaterThan(0);
    expect(existsSync(abs)).toBe(false);

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(vaultRes.status).toBe(200);
    const vault = (await vaultRes.json()) as {
      pages: Array<{ path: string }>;
      tombstones: Record<string, number>;
    };
    expect(vault.pages.map((p) => p.path)).not.toContain(pagePath);
    expect(vault.tombstones[pagePath]).toBeGreaterThan(0);

    const pageRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(pagePath)}`, {
      headers: auth,
    });
    expect(pageRes.status).toBe(404);
  });

  test("nested paths (1): PUT Col/Sub/a.md -> 200, vault lists it, GET returns content", async () => {
    const paired = await pairDevice("Nested Path Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const pagePath = "Col/Sub/a.md";
    const content = "# Nested\n\nnested content";

    const putRes = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ path: pagePath, content }),
    });
    expect(putRes.status).toBe(200);
    const put = (await putRes.json()) as { path: string; sha256: string; conflict: boolean };
    expect(put.path).toBe(pagePath);
    expect(put.conflict).toBe(false);

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(vaultRes.status).toBe(200);
    const vault = (await vaultRes.json()) as {
      collections: string[];
      pages: Array<{ path: string; collection: string }>;
    };
    expect(vault.collections).toContain("Col");
    expect(vault.pages.map((p) => p.path)).toContain(pagePath);

    const pageRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(pagePath)}`, {
      headers: auth,
    });
    expect(pageRes.status).toBe(200);
    const page = (await pageRes.json()) as {
      path: string;
      collection: string;
      name: string;
      content: string;
      sha256: string;
    };
    expect(page.path).toBe(pagePath);
    expect(page.collection).toBe("Col");
    expect(page.name).toBe("a.md");
    expect(page.content).toBe(content);
    expect(page.sha256).toBe(put.sha256);
  });

  test("nested paths (2): grammar rejects root, 9-segment, dot, empty-segment and traversal paths -> 400", async () => {
    const paired = await pairDevice("Nested Grammar Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };

    // Boundary: collection + 6 folders + file = 8 segments is the deepest
    // valid path (normalizePagePath: 2..MAX_SEGMENTS, MAX_SEGMENTS = 8).
    const boundaryPath = "Col/s1/s2/s3/s4/s5/s6/a.md";
    const boundaryPut = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ path: boundaryPath, content: "boundary" }),
    });
    expect(boundaryPut.status).toBe(200);

    // Root page (1 segment), 9 segments, dot segment, empty interior
    // segment (rejected, not filtered), and traversal: PUT and GET both
    // run normalizePagePath and reject with 400 before touching disk.
    const rejected = [
      "a.md",
      "Col/s1/s2/s3/s4/s5/s6/s7/a.md",
      "Col/./a.md",
      "Col//a.md",
      "../evil.md",
      "Col/../evil.md",
    ];
    for (const path of rejected) {
      const putRes = await fetch(`${baseUrl}/api/page`, {
        method: "PUT",
        headers: auth,
        body: JSON.stringify({ path, content: "must not be written" }),
      });
      expect(putRes.status).toBe(400);
      expect(await putRes.json()).toEqual({ error: "Invalid page payload" });

      const getRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(path)}`, {
        headers: auth,
      });
      expect(getRes.status).toBe(400);
      expect(await getRes.json()).toEqual({ error: "Invalid page path" });
    }

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(vaultRes.status).toBe(200);
    const vault = (await vaultRes.json()) as {
      pages: Array<{ path: string; collection: string }>;
    };
    expect(vault.pages.filter((p) => p.collection === "Col").map((p) => p.path)).toEqual([
      boundaryPath,
    ]);
  });

  test("nested paths (3): rename Col/a.md -> Col/Sub/a.md cross-dir -> 200 + tombstone old path", async () => {
    const paired = await pairDevice("Nested Rename Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const fromPath = "Col/a.md";
    const toPath = "Col/Sub/a.md";
    const content = "rename me across dirs";

    const putRes = await fetch(`${baseUrl}/api/page`, {
      method: "PUT",
      headers: auth,
      body: JSON.stringify({ path: fromPath, content }),
    });
    expect(putRes.status).toBe(200);
    const put = (await putRes.json()) as { sha256: string };

    const renameRes = await fetch(`${baseUrl}/api/page/rename`, {
      method: "POST",
      headers: auth,
      body: JSON.stringify({ from: fromPath, to: toPath }),
    });
    expect(renameRes.status).toBe(200);
    const renamed = (await renameRes.json()) as { path: string; sha256: string; conflict: boolean };
    expect(renamed.path).toBe(toPath);
    expect(renamed.conflict).toBe(false);
    expect(renamed.sha256).toBe(put.sha256);

    expect(existsSync(join(workDir, "vault", "Col", "a.md"))).toBe(false);
    expect(existsSync(join(workDir, "vault", "Col", "Sub", "a.md"))).toBe(true);

    const oldRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(fromPath)}`, {
      headers: auth,
    });
    expect(oldRes.status).toBe(404);

    const newRes = await fetch(`${baseUrl}/api/page?path=${encodeURIComponent(toPath)}`, {
      headers: auth,
    });
    expect(newRes.status).toBe(200);
    expect(((await newRes.json()) as { content: string }).content).toBe(content);

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(vaultRes.status).toBe(200);
    const vault = (await vaultRes.json()) as {
      pages: Array<{ path: string }>;
      tombstones: Record<string, number>;
    };
    expect(vault.pages.map((p) => p.path)).toContain(toPath);
    expect(vault.pages.map((p) => p.path)).not.toContain(fromPath);
    expect(vault.tombstones[fromPath]).toBeGreaterThan(0);
    expect(vault.tombstones[toPath]).toBeUndefined();
  });

  test("nested paths (4): forced DELETE /api/collection Col tombstones every nested page, vault empty for Col", async () => {
    const paired = await pairDevice("Nested Collection Delete Phone");
    const auth = { Authorization: `Bearer ${paired.deviceToken}`, "Content-Type": "application/json" };
    const paths = ["Col/a.md", "Col/Sub/b.md", "Col/Sub/Deep/c.md"];

    for (const path of paths) {
      const putRes = await fetch(`${baseUrl}/api/page`, {
        method: "PUT",
        headers: auth,
        body: JSON.stringify({ path, content: `content of ${path}` }),
      });
      expect(putRes.status).toBe(200);
    }

    // Non-empty without force is refused (409) and deletes nothing; the
    // nested tombstoning below runs only on the forced delete.
    const unforced = await fetch(`${baseUrl}/api/collection?name=${encodeURIComponent("Col")}`, {
      method: "DELETE",
      headers: auth,
    });
    expect(unforced.status).toBe(409);
    expect(await unforced.json()).toEqual({ error: "Collection is not empty" });

    const beforeRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    const before = (await beforeRes.json()) as { pages: Array<{ path: string }> };
    for (const path of paths) {
      expect(before.pages.map((p) => p.path)).toContain(path);
    }

    const deleteRes = await fetch(
      `${baseUrl}/api/collection?name=${encodeURIComponent("Col")}&force=1`,
      { method: "DELETE", headers: auth },
    );
    expect(deleteRes.status).toBe(200);
    expect(await deleteRes.json()).toEqual({ ok: true, name: "Col" });

    const vaultRes = await fetch(`${baseUrl}/api/vault`, { headers: auth });
    expect(vaultRes.status).toBe(200);
    const vault = (await vaultRes.json()) as {
      collections: string[];
      pages: Array<{ path: string; collection: string }>;
      tombstones: Record<string, number>;
      collectionTombstones: string[];
    };
    expect(vault.collections).not.toContain("Col");
    expect(vault.pages.filter((p) => p.collection === "Col")).toEqual([]);
    expect(vault.pages.map((p) => p.path).some((p) => p.startsWith("Col/"))).toBe(false);
    for (const path of paths) {
      expect(vault.tombstones[path]).toBeGreaterThan(0);
    }
    expect(vault.collectionTombstones).toContain("Col");

    const pageRes = await fetch(
      `${baseUrl}/api/page?path=${encodeURIComponent("Col/Sub/Deep/c.md")}`,
      { headers: auth },
    );
    expect(pageRes.status).toBe(404);
  });
});

describe("notesmax sync daemon TLS transport", () => {
  const tlsFetch = (url: string, init: RequestInit = {}) =>
    fetch(url, { ...init, tls: { rejectUnauthorized: false } } as RequestInit);

  function withPlaintextOptOut<T>(fn: () => T): T {
    const prev = process.env.NOTESMAX_ALLOW_PLAINTEXT;
    delete process.env.NOTESMAX_ALLOW_PLAINTEXT;
    try {
      return fn();
    } finally {
      if (prev === undefined) delete process.env.NOTESMAX_ALLOW_PLAINTEXT;
      else process.env.NOTESMAX_ALLOW_PLAINTEXT = prev;
    }
  }

  function startTlsDaemon(vaultDir: string) {
    return withPlaintextOptOut(() =>
      createSyncDaemon({
        vaultDir,
        port: 0,
        notesmaxConfPath: join(workDir, "notesmax.conf"),
        enableSystemClipboard: false,
      }),
    );
  }

  test("defaults to generated pinned HTTPS on 0.0.0.0 and requires the pin to pair", async () => {
    const vaultDir = join(workDir, "vault-tls");
    const tlsDaemon = startTlsDaemon(vaultDir);
    try {
      expect(tlsDaemon.tlsEnabled).toBe(true);
      expect(tlsDaemon.server.hostname).toBe("0.0.0.0");
      expect(tlsDaemon.certFingerprint).toMatch(/^[0-9a-f]{64}$/);

      const tlsDir = join(vaultDir, ".notesmax-sync", "tls");
      const certPath = join(tlsDir, "cert.pem");
      const keyPath = join(tlsDir, "key.pem");
      expect(existsSync(certPath)).toBe(true);
      expect(existsSync(keyPath)).toBe(true);
      expect(statSync(tlsDir).mode & 0o777).toBe(0o700);
      expect(statSync(certPath).mode & 0o777).toBe(0o600);
      expect(statSync(keyPath).mode & 0o777).toBe(0o600);
      const certPem = readFileSync(certPath);
      expect(certificateFingerprint(certPem)).toBe(tlsDaemon.certFingerprint);
      expect(normalizeCertFingerprint(tlsDaemon.certFingerprint.toUpperCase().replace(/(..)/g, "$1:").slice(0, -1)))
        .toBe(tlsDaemon.certFingerprint);

      const httpsBase = `https://127.0.0.1:${tlsDaemon.server.port}`;
      const localToken = readFileSync(join(vaultDir, ".notesmax-sync", "local-admin.token"), "utf8").trim();
      const localHeaders = { "x-notesmax-admin-token": localToken };

      const statusRes = await tlsFetch(`${httpsBase}/local/status`, { headers: localHeaders });
      expect(statusRes.status).toBe(200);
      const status = (await statusRes.json()) as {
        tls: boolean;
        certFingerprint: string;
        urls: string[];
      };
      expect(status.tls).toBe(true);
      expect(status.certFingerprint).toBe(tlsDaemon.certFingerprint);
      expect(status.urls.every((u) => u.startsWith("https://"))).toBe(true);

      const qrRes = await tlsFetch(`${httpsBase}/local/pair-qr`, {
        method: "POST",
        headers: { "Content-Type": "application/json", ...localHeaders },
      });
      expect(qrRes.status).toBe(200);
      const qrBody = (await qrRes.json()) as {
        payload: string;
        certFingerprint: string;
        urls: string[];
      };
      const payload = JSON.parse(qrBody.payload) as {
        v: number;
        pairToken: string;
        certFingerprint: string;
        urls: string[];
      };
      expect(payload.v).toBe(2);
      expect(payload.certFingerprint).toBe(tlsDaemon.certFingerprint);
      expect(payload.certFingerprint).toBe(qrBody.certFingerprint);
      expect(payload.urls.every((u) => u.startsWith("https://"))).toBe(true);

      const certInfo = await tlsFetch(`${httpsBase}/api/cert-fingerprint`);
      expect(certInfo.status).toBe(200);
      expect(await certInfo.json()).toEqual({ tls: true, certFingerprint: tlsDaemon.certFingerprint });

      const pairBody = JSON.stringify({ pairToken: payload.pairToken, deviceName: "Test Phone" });
      const pairInit: RequestInit = {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: pairBody,
      };

      // Fail closed: no pin header -> 403, wrong pin -> 403.
      const noPin = await tlsFetch(`${httpsBase}/api/pair`, pairInit);
      expect(noPin.status).toBe(403);
      expect(((await noPin.json()) as { code: string }).code).toBe("cert_pin_required");
      const wrongPin = await tlsFetch(`${httpsBase}/api/pair`, {
        ...pairInit,
        headers: {
          "Content-Type": "application/json",
          "x-notesmax-cert-fingerprint": "0".repeat(64),
        },
      });
      expect(wrongPin.status).toBe(403);

      // Matching pin (even with colons/uppercase) pairs and returns https URLs.
      const colonPin = tlsDaemon.certFingerprint.toUpperCase().replace(/(..)(?!$)/g, "$1:");
      const okPair = await tlsFetch(`${httpsBase}/api/pair`, {
        ...pairInit,
        headers: { "Content-Type": "application/json", "x-notesmax-cert-fingerprint": colonPin },
      });
      expect(okPair.status).toBe(200);
      const paired = (await okPair.json()) as {
        deviceToken: string;
        certFingerprint: string;
        urls: string[];
      };
      expect(paired.deviceToken.length).toBeGreaterThan(20);
      expect(paired.certFingerprint).toBe(tlsDaemon.certFingerprint);
      expect(paired.urls.every((u) => u.startsWith("https://"))).toBe(true);

      const ping = await tlsFetch(`${httpsBase}/api/ping`, {
        headers: { Authorization: `Bearer ${paired.deviceToken}` },
      });
      expect(ping.status).toBe(200);
    } finally {
      tlsDaemon.stop();
    }

    // Restarting reuses the generated cert (paired phones keep their pin).
    const restarted = startTlsDaemon(vaultDir);
    try {
      expect(restarted.certFingerprint).toBe(tlsDaemon.certFingerprint);
    } finally {
      restarted.stop();
    }
  });

  test("NOTESMAX_ALLOW_PLAINTEXT=1 binds loopback by default and serves plain HTTP with no pin", async () => {
    const vaultDir = join(workDir, "vault-plain");
    process.env.NOTESMAX_ALLOW_PLAINTEXT = "1";
    const plainDaemon = createSyncDaemon({
      vaultDir,
      port: 0,
      notesmaxConfPath: join(workDir, "notesmax.conf"),
      enableSystemClipboard: false,
    });
    try {
      expect(plainDaemon.tlsEnabled).toBe(false);
      expect(plainDaemon.server.hostname).toBe("127.0.0.1");
      expect(existsSync(join(vaultDir, ".notesmax-sync", "tls", "cert.pem"))).toBe(false);
      const base = `http://127.0.0.1:${plainDaemon.server.port}`;
      const localToken = readFileSync(join(vaultDir, ".notesmax-sync", "local-admin.token"), "utf8").trim();
      const qrRes = await fetch(`${base}/local/pair-qr`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "x-notesmax-admin-token": localToken },
      });
      expect(qrRes.status).toBe(200);
      const qrBody = (await qrRes.json()) as { payload: string };
      const payload = JSON.parse(qrBody.payload) as { v: number; pairToken: string; certFingerprint?: string };
      expect(payload.v).toBe(1);
      expect(payload.certFingerprint).toBeUndefined();
      const pairRes = await fetch(`${base}/api/pair`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ pairToken: payload.pairToken, deviceName: "Test Phone" }),
      });
      expect(pairRes.status).toBe(200);
    } finally {
      plainDaemon.stop();
    }
  });

});
