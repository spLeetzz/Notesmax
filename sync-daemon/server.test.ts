import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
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
    const qrRes = await fetch(`${baseUrl}/local/pair-qr`, { method: "POST" });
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
    const qr2Res = await fetch(`${baseUrl}/local/pair-qr`, { method: "POST" });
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
    const qr3Res = await fetch(`${baseUrl}/local/pair-qr`, { method: "POST" });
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
    const qrRes = await fetch(`${baseUrl}/local/pair-qr`, { method: "POST" });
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
});
