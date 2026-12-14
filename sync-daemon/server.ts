import { createHash, randomBytes } from "node:crypto";
import { existsSync, mkdirSync, readdirSync, readFileSync, renameSync, rmSync, statSync, unlinkSync, writeFileSync, chmodSync } from "node:fs";
import { hostname, homedir, networkInterfaces } from "node:os";
import { basename, dirname, join, normalize, relative, resolve, sep } from "node:path";
import { ClipboardBridge, type ClipboardProvider } from "./clipboard";

export interface PairedDevice {
  id: string;
  name: string;
  tokenHash: string;
  createdAtMs: number;
  lastSeenMs: number;
}

export interface PageManifest {
  path: string;
  collection: string;
  name: string;
  title: string;
  updatedAtMs: number;
  sha256: string;
  size: number;
}

export interface SyncServerOptions {
  vaultDir?: string;
  port?: number;
  host?: string;
  notesmaxConfPath?: string;
  /** @deprecated old name, still accepted as an alias for notesmaxConfPath. */
  omawriteConfPath?: string;
  enableSystemClipboard?: boolean;
  clipboardProvider?: ClipboardProvider;
}

interface PendingPair {
  token: string;
  shortCode: string;
  expiresAtMs: number;
}

interface SyncSettings {
  shareAiOnPair: boolean;
}

const SYNC_META_DIR = ".notesmax-sync";
const LEGACY_SYNC_META_DIR = ".omawrite-sync";
const DEFAULT_PORT = 47821;
const PAIR_TTL_MS = 5 * 60 * 1000;
const HISTORY_VERSION_LIMIT = 50;

export function sha256Hex(input: string): string {
  return createHash("sha256").update(input, "utf8").digest("hex");
}

function sha1Hex(input: string): string {
  return createHash("sha1").update(input, "utf8").digest("hex");
}

export function sanitizeCollectionName(raw: string): string | null {
  const cleaned = raw.trim().replace(/[\\/:*?"<>|]/g, "-").replace(/\s+/g, " ");
  if (!cleaned || cleaned === "." || cleaned === ".." || cleaned.startsWith(".")) {
    return null;
  }
  return cleaned;
}

export function normalizePagePath(raw: string): string | null {
  const unified = raw.trim().replace(/\\/g, "/").replace(/^\/+/, "");
  if (!unified || unified.includes("\0")) return null;
  const parts = unified.split("/").filter(Boolean);
  if (parts.length !== 2) return null;
  const [collection, rawFile] = parts;
  if (!collection || !rawFile) return null;
  if (collection.startsWith(".") || rawFile.startsWith(".")) return null;
  if (collection === ".." || rawFile === ".." || collection === "." || rawFile === ".") return null;
  if (/[\\/:*?"<>|]/.test(collection) || /[\\/:*?"<>|]/.test(rawFile)) return null;
  const fileName = rawFile.endsWith(".md") ? rawFile : `${rawFile}.md`;
  return `${collection}/${fileName}`;
}

function extractTitle(fileName: string, content: string): string {
  const firstHeading = content.match(/^#\s+(.+)$/m);
  if (firstHeading?.[1]?.trim()) return firstHeading[1].trim();
  return fileName.replace(/\.md$/i, "");
}

function isLocalAddress(addr: string | undefined): boolean {
  if (!addr) return false;
  return addr === "127.0.0.1" || addr === "::1" || addr === "::ffff:127.0.0.1";
}

function discoverUrls(port: number): string[] {
  const ifaces = networkInterfaces();
  const lan: string[] = [];
  const tailscale: string[] = [];

  for (const [name, addrs] of Object.entries(ifaces)) {
    if (!addrs) continue;
    for (const info of addrs) {
      if (info.family !== "IPv4" || info.internal) continue;
      const ip = info.address;
      if (name.startsWith("tailscale") || ip.startsWith("100.")) {
        tailscale.push(`http://${ip}:${port}`);
      } else if (
        ip.startsWith("192.168.") ||
        ip.startsWith("10.") ||
        /^172\.(1[6-9]|2\d|3[01])\./.test(ip)
      ) {
        lan.push(`http://${ip}:${port}`);
      }
    }
  }

  return [...new Set([...lan, ...tailscale])];
}

function readNotesmaxAiConfig(confPath: string): {
  enabled: boolean;
  baseUrl: string;
  apiKey: string;
  model: string;
} | null {
  if (!existsSync(confPath)) return null;
  const raw = readFileSync(confPath, "utf8");
  let inAi = false;
  const values: Record<string, string> = {};
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#") || trimmed.startsWith(";")) continue;
    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
      inAi = trimmed.slice(1, -1).trim() === "ai";
      continue;
    }
    const eq = trimmed.indexOf("=");
    if (eq < 0) continue;
    const key = trimmed.slice(0, eq).trim();
    const val = trimmed.slice(eq + 1).trim();
    if (inAi) {
      values[key] = val;
    } else if (key.startsWith("ai/")) {
      values[key.slice(3)] = val;
    }
  }
  if (!values.baseUrl && !values.model && !values.apiKey) return null;
  return {
    enabled: values.enabled !== "false",
    baseUrl: values.baseUrl || "https://api.openai.com/v1",
    apiKey: values.apiKey || "",
    model: values.model || "",
  };
}

function generateShortCode(): string {
  const alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
  const bytes = randomBytes(6);
  let code = "";
  for (let i = 0; i < 6; i++) {
    code += alphabet[bytes[i] % alphabet.length];
    if (i === 2) code += "-";
  }
  return code;
}

function generateQrPngBase64(text: string): string | null {
  try {
    const proc = Bun.spawnSync(["qrencode", "-t", "PNG", "-s", "8", "-m", "2", "-o", "-", text], {
      stdout: "pipe",
      stderr: "pipe",
    });
    if (proc.exitCode === 0 && proc.stdout.length > 0) {
      return Buffer.from(proc.stdout).toString("base64");
    }
  } catch {
    // qrencode unavailable
  }
  return null;
}

export function createSyncDaemon(options: SyncServerOptions = {}) {
  const docsDir = join(homedir(), "Documents");
  const defaultVaultDir = existsSync(join(docsDir, "Notesmax"))
    ? join(docsDir, "Notesmax")
    : existsSync(join(docsDir, "Omawrite"))
      ? join(docsDir, "Omawrite")
      : join(docsDir, "Notesmax");
  const vaultDir = resolve(
    options.vaultDir ||
      process.env.NOTESMAX_VAULT_DIR ||
      process.env.OMAWRITE_VAULT_DIR ||
      defaultVaultDir,
  );
  const metaDir = join(vaultDir, SYNC_META_DIR);
  const devicesFile = join(metaDir, "devices.json");
  const tombstonesFile = join(metaDir, "tombstones.json");
  const manifestFile = join(metaDir, "manifest.json");
  const historyDir = join(metaDir, "history");
  const settingsFile = join(metaDir, "settings.json");
  const notesmaxConfCandidates = [
    join(homedir(), ".config", "Notesmax", "notesmax.conf"),
    join(homedir(), ".config", "Omacom", "omawrite.conf"),
  ];
  const notesmaxConfPath =
    options.notesmaxConfPath ||
    options.omawriteConfPath ||
    notesmaxConfCandidates.find((p) => existsSync(p)) ||
    notesmaxConfCandidates[0];

  mkdirSync(vaultDir, { recursive: true });
  // One-time carry-over of paired devices/settings from the old meta dir name.
  const legacyMetaDir = join(vaultDir, LEGACY_SYNC_META_DIR);
  if (!existsSync(metaDir) && existsSync(legacyMetaDir)) {
    renameSync(legacyMetaDir, metaDir);
  }
  mkdirSync(metaDir, { recursive: true });

  // Ensure a clean default Inbox collection exists on first run.
  const existingCollections = readdirSync(vaultDir, { withFileTypes: true }).filter(
    (d) => d.isDirectory() && !d.name.startsWith("."),
  );
  if (existingCollections.length === 0) {
    const inboxDir = join(vaultDir, "Inbox");
    mkdirSync(inboxDir, { recursive: true });
    writeFileSync(
      join(inboxDir, "Welcome.md"),
      "# Welcome to Notesmax\n\nYour notes live as plain Markdown files inside collections.\n",
      "utf8",
    );
  }

  function loadJson<T>(filePath: string, fallback: T): T {
    if (!existsSync(filePath)) return fallback;
    try {
      return JSON.parse(readFileSync(filePath, "utf8")) as T;
    } catch {
      return fallback;
    }
  }

  function saveJson(filePath: string, data: unknown, secret = false) {
    const tmp = `${filePath}.tmp-${process.pid}-${Date.now()}`;
    writeFileSync(tmp, JSON.stringify(data, null, 2) + "\n", "utf8");
    if (secret) chmodSync(tmp, 0o600);
    renameSync(tmp, filePath);
  }

  let devices: PairedDevice[] = loadJson<PairedDevice[]>(devicesFile, []);
  let tombstones: Record<string, number> = loadJson<Record<string, number>>(tombstonesFile, {});
  let manifest: Record<string, string> = loadJson<Record<string, string>>(manifestFile, {});
  let settings: SyncSettings = loadJson<SyncSettings>(settingsFile, { shareAiOnPair: false });
  let pendingPair: PendingPair | null = null;
  const clipboard = new ClipboardBridge(
    options.enableSystemClipboard ?? true,
    options.clipboardProvider,
  );

  function persistDevices() {
    saveJson(devicesFile, devices, true);
  }

  function persistTombstones() {
    saveJson(tombstonesFile, tombstones, false);
  }

  function persistSettings() {
    saveJson(settingsFile, settings, false);
  }

  function resolveInsideVault(relPath: string): string {
    const abs = resolve(vaultDir, relPath);
    if (!abs.startsWith(vaultDir + sep)) {
      throw new Error("Path escapes vault");
    }
    return abs;
  }

  function listCollections(): string[] {
    return readdirSync(vaultDir, { withFileTypes: true })
      .filter((d) => d.isDirectory() && !d.name.startsWith("."))
      .map((d) => d.name)
      .sort((a, b) => a.localeCompare(b, undefined, { sensitivity: "base" }));
  }

  function listPages(): PageManifest[] {
    const pages: PageManifest[] = [];
    for (const collection of listCollections()) {
      const colDir = join(vaultDir, collection);
      for (const entry of readdirSync(colDir, { withFileTypes: true })) {
        if (!entry.isFile() || entry.name.startsWith(".") || !entry.name.endsWith(".md")) continue;
        const abs = join(colDir, entry.name);
        const st = statSync(abs);
        const content = readFileSync(abs, "utf8");
        pages.push({
          path: `${collection}/${entry.name}`,
          collection,
          name: entry.name,
          title: extractTitle(entry.name, content),
          updatedAtMs: Math.round(st.mtimeMs),
          sha256: sha256Hex(content),
          size: st.size,
        });
      }
    }
    pages.sort((a, b) => b.updatedAtMs - a.updatedAtMs);
    return pages;
  }

  function historyDirFor(relPath: string): string {
    return join(historyDir, sha1Hex(relPath));
  }

  function pruneHistory(dir: string) {
    try {
      const names = readdirSync(dir).filter((name) => /^\d+-[0-9a-f]{64}\.md$/.test(name));
      if (names.length <= HISTORY_VERSION_LIMIT) return;
      const entries = names.map((name) => {
        let fileMtimeMs = 0;
        try {
          fileMtimeMs = statSync(join(dir, name)).mtimeMs;
        } catch {
          // Embedded timestamp below still orders this entry.
        }
        return { name, updatedAtMs: Number(name.split("-")[0]), fileMtimeMs };
      });
      entries.sort(
        (a, b) =>
          b.updatedAtMs - a.updatedAtMs || b.fileMtimeMs - a.fileMtimeMs || b.name.localeCompare(a.name),
      );
      for (const entry of entries.slice(HISTORY_VERSION_LIMIT)) {
        try {
          unlinkSync(join(dir, entry.name));
        } catch {
          // Best-effort prune.
        }
      }
    } catch {
      // Pruning must never break the write that triggered it.
    }
  }

  function storeVersion(relPath: string, content: string, updatedAtMs: number) {
    try {
      const dir = historyDirFor(relPath);
      mkdirSync(dir, { recursive: true });
      const dest = join(dir, `${Math.round(updatedAtMs)}-${sha256Hex(content)}.md`);
      if (!existsSync(dest)) {
        const tmp = `${dest}.tmp-${process.pid}-${Date.now()}`;
        writeFileSync(tmp, content, "utf8");
        renameSync(tmp, dest);
      }
      pruneHistory(dir);
    } catch {
      // History is best-effort: never fail the sync write on versioning errors.
    }
  }

  function storeCurrentVersion(relPath: string) {
    try {
      const abs = resolveInsideVault(relPath);
      if (!existsSync(abs)) return;
      storeVersion(relPath, readFileSync(abs, "utf8"), Math.round(statSync(abs).mtimeMs));
    } catch {
      // Best-effort, see storeVersion.
    }
  }

  function listVersions(relPath: string) {
    try {
      const dir = historyDirFor(relPath);
      if (!existsSync(dir)) return [];
      const versions: Array<{
        id: string;
        updatedAtMs: number;
        sha256: string;
        sizeBytes: number;
        fileMtimeMs: number;
      }> = [];
      for (const name of readdirSync(dir)) {
        const match = name.match(/^(\d+)-([0-9a-f]{64})\.md$/);
        const tsPart = match?.[1];
        const shaPart = match?.[2];
        if (!tsPart || !shaPart) continue;
        try {
          const st = statSync(join(dir, name));
          if (!st.isFile()) continue;
          versions.push({
            id: name.slice(0, -3),
            updatedAtMs: Number(tsPart),
            sha256: shaPart,
            sizeBytes: st.size,
            fileMtimeMs: st.mtimeMs,
          });
        } catch {
          // Skip unreadable history entries.
        }
      }
      versions.sort(
        (a, b) =>
          b.updatedAtMs - a.updatedAtMs || b.fileMtimeMs - a.fileMtimeMs || b.id.localeCompare(a.id),
      );
      return versions.map(({ id, updatedAtMs, sha256, sizeBytes }) => ({ id, updatedAtMs, sha256, sizeBytes }));
    } catch {
      return [];
    }
  }

  function readVersion(relPath: string, versionId: string): string | null {
    if (typeof versionId !== "string" || !/^\d+-[0-9a-f]{64}$/.test(versionId)) return null;
    try {
      const file = join(historyDirFor(relPath), `${versionId}.md`);
      if (!existsSync(file)) return null;
      return readFileSync(file, "utf8");
    } catch {
      return null;
    }
  }

  function persistManifest() {
    try {
      saveJson(manifestFile, manifest, false);
    } catch {
      // Manifest is reconciled on startup; never fail a page write for it.
    }
  }

  function rememberPage(relPath: string, sha256: string) {
    manifest[relPath] = sha256;
    persistManifest();
  }

  function forgetPage(relPath: string) {
    if (relPath in manifest) {
      delete manifest[relPath];
      persistManifest();
    }
  }

  // Startup-only reconciler: manifest is the last-known page -> sha256 map.
  // A manifest path missing on disk with no tombstone was deleted directly on
  // disk while the daemon was down, so mint a tombstone to propagate it. If
  // its sha matches exactly one untracked file on disk it was renamed instead,
  // so adopt the new path silently. Must never prevent startup.
  function reconcileManifestWithDisk() {
    try {
      const previous = manifest;
      const onDisk = new Map<string, string>();
      for (const page of listPages()) {
        onDisk.set(page.path, page.sha256);
      }

      const untrackedBySha = new Map<string, string[]>();
      for (const [relPath, sha] of onDisk) {
        if (relPath in previous) continue;
        const existing = untrackedBySha.get(sha);
        if (existing) existing.push(relPath);
        else untrackedBySha.set(sha, [relPath]);
      }

      const claimed = new Set<string>();
      const now = Date.now();
      for (const [relPath, sha] of Object.entries(previous)) {
        if (onDisk.has(relPath) || relPath in tombstones) continue;
        const candidates = (untrackedBySha.get(sha) || []).filter((candidate) => !claimed.has(candidate));
        if (candidates.length === 1 && candidates[0]) {
          claimed.add(candidates[0]);
        } else {
          tombstones[relPath] = now;
        }
      }

      const rebuilt: Record<string, string> = {};
      for (const [relPath, sha] of onDisk) {
        rebuilt[relPath] = sha;
      }
      manifest = rebuilt;
      persistManifest();
      persistTombstones();
    } catch {
      // Reconciler must never prevent startup.
    }
  }

  function authenticate(req: Request): PairedDevice | null {
    const auth = req.headers.get("authorization") || "";
    if (!auth.startsWith("Bearer ")) return null;
    const token = auth.slice(7).trim();
    if (!token) return null;
    const hash = sha256Hex(token);
    const dev = devices.find((d) => d.tokenHash === hash) || null;
    if (dev) {
      dev.lastSeenMs = Date.now();
      persistDevices();
    }
    return dev;
  }

  function json(data: unknown, status = 200): Response {
    return new Response(JSON.stringify(data), {
      status,
      headers: {
        "Content-Type": "application/json; charset=utf-8",
        "Cache-Control": "no-store",
      },
    });
  }

  // Reconcile manifest/tombstones with pages deleted or renamed on disk while down.
  reconcileManifestWithDisk();

  const server = Bun.serve({
    hostname: options.host || process.env.NOTESMAX_SYNC_HOST || process.env.OMAWRITE_SYNC_HOST || "0.0.0.0",
    port: options.port ?? Number(process.env.NOTESMAX_SYNC_PORT || process.env.OMAWRITE_SYNC_PORT || DEFAULT_PORT),
    async fetch(req, srv) {
      const url = new URL(req.url);
      const pathname = url.pathname;
      const clientIp = srv.requestIP(req)?.address;

      // Local-only admin endpoints for Desktop Notesmax
      if (pathname.startsWith("/local/")) {
        if (!isLocalAddress(clientIp)) {
          return json({ error: "Local access only" }, 403);
        }

        if (req.method === "GET" && pathname === "/local/status") {
          return json({
            ok: true,
            port: srv.port,
            host: hostname(),
            vaultDir,
            clipboardProvider: clipboard.providerName,
            urls: discoverUrls(srv.port),
            shareAiOnPair: settings.shareAiOnPair,
            pairedDevices: devices.map((d) => ({
              id: d.id,
              name: d.name,
              createdAtMs: d.createdAtMs,
              lastSeenMs: d.lastSeenMs,
            })),
          });
        }

        if (req.method === "POST" && pathname === "/local/pair-qr") {
          const token = randomBytes(24).toString("hex");
          const shortCode = generateShortCode();
          const expiresAtMs = Date.now() + PAIR_TTL_MS;
          pendingPair = { token, shortCode, expiresAtMs };
          const urls = discoverUrls(srv.port);
          const payloadObj = {
            v: 1,
            urls,
            pairToken: token,
            name: hostname(),
          };
          const payload = JSON.stringify(payloadObj);
          const qrPngBase64 = generateQrPngBase64(payload);
          return json({
            payload,
            shortCode,
            urls,
            expiresAtMs,
            qrPngBase64,
          });
        }

        if (req.method === "POST" && pathname === "/local/settings") {
          const body = (await req.json().catch(() => ({}))) as Partial<SyncSettings>;
          if (typeof body.shareAiOnPair === "boolean") {
            settings.shareAiOnPair = body.shareAiOnPair;
            persistSettings();
          }
          return json({ ok: true, shareAiOnPair: settings.shareAiOnPair });
        }

        if (req.method === "DELETE" && pathname.startsWith("/local/devices/")) {
          const id = decodeURIComponent(pathname.slice("/local/devices/".length));
          const before = devices.length;
          devices = devices.filter((d) => d.id !== id);
          if (devices.length !== before) persistDevices();
          return json({ ok: true, removed: devices.length !== before });
        }

        return json({ error: "Not found" }, 404);
      }

      // Pairing endpoint (consumes short-lived QR pairToken OR manual LAN shortCode)
      if (req.method === "POST" && pathname === "/api/pair") {
        const body = (await req.json().catch(() => null)) as
          | { pairToken?: string; shortCode?: string; deviceName?: string }
          | null;
        const providedToken = body?.pairToken?.trim() || "";
        const providedCode = (body?.shortCode || "").trim().toUpperCase().replace(/\s+/g, "");
        if (!providedToken && !providedCode) {
          return json({ error: "Missing pairToken or shortCode" }, 400);
        }
        if (!pendingPair || pendingPair.expiresAtMs < Date.now()) {
          pendingPair = null;
          return json({ error: "Pairing code expired — generate a new one on desktop." }, 401);
        }
        const normalizedExpected = pendingPair.shortCode.replace(/-/g, "");
        const normalizedProvided = providedCode.replace(/-/g, "");
        const tokenMatches = providedToken.length > 0 && providedToken === pendingPair.token;
        const codeMatches = normalizedProvided.length === 6 && normalizedProvided === normalizedExpected;
        if (!tokenMatches && !codeMatches) {
          return json({ error: "Invalid pairing token or code." }, 401);
        }
        // Single-use token consumed.
        pendingPair = null;

        const deviceToken = randomBytes(32).toString("hex");
        const deviceId = randomBytes(8).toString("hex");
        const now = Date.now();
        const device: PairedDevice = {
          id: deviceId,
          name: (body.deviceName || "Android Phone").trim().slice(0, 64),
          tokenHash: sha256Hex(deviceToken),
          createdAtMs: now,
          lastSeenMs: now,
        };
        devices.push(device);
        persistDevices();

        const aiConfig = settings.shareAiOnPair ? readNotesmaxAiConfig(notesmaxConfPath) : null;
        return json({
          deviceId,
          deviceToken,
          host: hostname(),
          urls: discoverUrls(srv.port),
          aiConfig,
        });
      }

      // All remaining /api/* routes require device bearer auth
      if (pathname.startsWith("/api/")) {
        const dev = authenticate(req);
        if (!dev) return json({ error: "Unauthorized" }, 401);

        if (req.method === "GET" && pathname === "/api/ping") {
          return json({
            ok: true,
            host: hostname(),
            deviceId: dev.id,
            serverTimeMs: Date.now(),
          });
        }

        if (req.method === "GET" && pathname === "/api/ai-config") {
          if (!settings.shareAiOnPair) {
            return json({ shared: false, aiConfig: null });
          }
          return json({ shared: true, aiConfig: readNotesmaxAiConfig(notesmaxConfPath) });
        }

        if (req.method === "GET" && pathname === "/api/clipboard") {
          const item = clipboard.getLatest();
          const sinceSha = url.searchParams.get("sinceSha") || "";
          if (!item || (sinceSha && item.sha256 === sinceSha)) {
            return json({ changed: false, item: null });
          }
          return json({ changed: true, item });
        }

        if (req.method === "PUT" && pathname === "/api/clipboard") {
          const body = (await req.json().catch(() => null)) as
            | {
                kind?: "text" | "image";
                mime?: string;
                text?: string;
                dataBase64?: string;
              }
            | null;
          if (!body || (body.kind !== "text" && body.kind !== "image")) {
            return json({ error: "Invalid clipboard payload" }, 400);
          }
          try {
            const saved = clipboard.applyRemote({
              kind: body.kind,
              mime: body.mime,
              text: body.text,
              dataBase64: body.dataBase64,
              sourceDevice: dev.name,
            });
            return json({ ok: true, sha256: saved.sha256, updatedAtMs: saved.updatedAtMs });
          } catch (e) {
            return json({ error: (e as Error).message || "Clipboard update failed" }, 400);
          }
        }

        if (req.method === "GET" && pathname === "/api/vault") {
          return json({
            collections: listCollections(),
            pages: listPages(),
            tombstones,
            serverTimeMs: Date.now(),
          });
        }

        if (req.method === "GET" && pathname === "/api/page") {
          const rel = normalizePagePath(url.searchParams.get("path") || "");
          if (!rel) return json({ error: "Invalid page path" }, 400);
          const abs = resolveInsideVault(rel);
          if (!existsSync(abs)) return json({ error: "Page not found" }, 404);
          const content = readFileSync(abs, "utf8");
          const st = statSync(abs);
          const [collection, name] = rel.split("/");
          return json({
            path: rel,
            collection,
            name,
            title: extractTitle(name, content),
            content,
            updatedAtMs: Math.round(st.mtimeMs),
            sha256: sha256Hex(content),
          });
        }

        if (req.method === "GET" && pathname === "/api/page/history") {
          const rel = normalizePagePath(url.searchParams.get("path") || "");
          if (!rel) return json({ error: "Invalid page path" }, 400);
          return json({ path: rel, versions: listVersions(rel) });
        }

        if (req.method === "PUT" && pathname === "/api/page") {
          const body = (await req.json().catch(() => null)) as
            | { path?: string; content?: string; baseSha256?: string; force?: boolean }
            | null;
          const rel = normalizePagePath(body?.path || "");
          if (!rel || typeof body?.content !== "string") {
            return json({ error: "Invalid page payload" }, 400);
          }
          const abs = resolveInsideVault(rel);
          mkdirSync(dirname(abs), { recursive: true });

          if (!body.force && existsSync(abs)) {
            const current = readFileSync(abs, "utf8");
            const currentSha = sha256Hex(current);
            const expectedBase = body.baseSha256 || "";
            if (current !== body.content && currentSha !== expectedBase) {
              const st = statSync(abs);
              return json(
                {
                  conflict: true,
                  path: rel,
                  serverContent: current,
                  serverSha256: currentSha,
                  serverUpdatedAtMs: Math.round(st.mtimeMs),
                },
                409,
              );
            }
          }

          // Version-store the outgoing content first so this overwrite is undoable.
          if (existsSync(abs)) storeCurrentVersion(rel);

          const tmp = `${abs}.tmp-${process.pid}-${Date.now()}`;
          writeFileSync(tmp, body.content, "utf8");
          renameSync(tmp, abs);
          rememberPage(rel, sha256Hex(body.content));

          if (rel in tombstones) {
            delete tombstones[rel];
            persistTombstones();
          }

          const st = statSync(abs);
          return json({
            path: rel,
            updatedAtMs: Math.round(st.mtimeMs),
            sha256: sha256Hex(body.content),
            conflict: false,
          });
        }

        if (req.method === "POST" && pathname === "/api/page/restore") {
          const body = (await req.json().catch(() => null)) as
            | { path?: string; versionId?: string; baseSha256?: string }
            | null;
          const rel = normalizePagePath(body?.path || "");
          if (!rel) return json({ error: "Invalid page path" }, 400);
          const restored = readVersion(rel, body?.versionId || "");
          if (restored === null) return json({ error: "Version not found" }, 404);

          const abs = resolveInsideVault(rel);
          if (existsSync(abs)) {
            const current = readFileSync(abs, "utf8");
            const currentSha = sha256Hex(current);
            if (current !== restored && currentSha !== (body?.baseSha256 || "")) {
              const st = statSync(abs);
              return json(
                {
                  conflict: true,
                  path: rel,
                  serverContent: current,
                  serverSha256: currentSha,
                  serverUpdatedAtMs: Math.round(st.mtimeMs),
                },
                409,
              );
            }
            // Version-store the outgoing content first so this restore is undoable.
            storeCurrentVersion(rel);
          }

          mkdirSync(dirname(abs), { recursive: true });
          const tmp = `${abs}.tmp-${process.pid}-${Date.now()}`;
          writeFileSync(tmp, restored, "utf8");
          renameSync(tmp, abs);
          rememberPage(rel, sha256Hex(restored));

          if (rel in tombstones) {
            delete tombstones[rel];
            persistTombstones();
          }

          const st = statSync(abs);
          return json({
            path: rel,
            sha256: sha256Hex(restored),
            updatedAtMs: Math.round(st.mtimeMs),
            conflict: false,
          });
        }

        if (req.method === "DELETE" && pathname === "/api/page") {
          const rel = normalizePagePath(url.searchParams.get("path") || "");
          if (!rel) return json({ error: "Invalid page path" }, 400);
          const abs = resolveInsideVault(rel);
          // Version-store before unlink so the delete is undoable.
          if (existsSync(abs)) {
            storeCurrentVersion(rel);
            unlinkSync(abs);
          }
          forgetPage(rel);
          const deletedAtMs = Date.now();
          tombstones[rel] = deletedAtMs;
          persistTombstones();
          return json({ ok: true, path: rel, deletedAtMs });
        }

        if (req.method === "POST" && pathname === "/api/collection") {
          const body = (await req.json().catch(() => null)) as { name?: string } | null;
          const name = sanitizeCollectionName(body?.name || "");
          if (!name) return json({ error: "Invalid collection name" }, 400);
          mkdirSync(resolveInsideVault(name), { recursive: true });
          return json({ ok: true, name });
        }

        if (req.method === "DELETE" && pathname === "/api/collection") {
          const name = sanitizeCollectionName(url.searchParams.get("name") || "");
          if (!name) return json({ error: "Invalid collection name" }, 400);
          const abs = resolveInsideVault(name);
          if (!existsSync(abs)) return json({ ok: true, name });
          const entries = readdirSync(abs);
          if (entries.length > 0 && url.searchParams.get("force") !== "1") {
            return json({ error: "Collection is not empty" }, 409);
          }
          const now = Date.now();
          for (const file of entries) {
            if (file.endsWith(".md")) {
              // Version-store each page before the recursive delete below.
              storeCurrentVersion(`${name}/${file}`);
              tombstones[`${name}/${file}`] = now;
              delete manifest[`${name}/${file}`];
            }
          }
          rmSync(abs, { recursive: true, force: true });
          persistManifest();
          persistTombstones();
          return json({ ok: true, name });
        }

        return json({ error: "Not found" }, 404);
      }

      return json({ service: "notesmax-sync", ok: true });
    },
  });

  return {
    server,
    vaultDir,
    stop: () => {
      clipboard.stop();
      server.stop(true);
    },
  };
}

if (import.meta.main) {
  const daemon = createSyncDaemon();
  console.log(
    `[notesmax-sync] listening on http://0.0.0.0:${daemon.server.port} (vault: ${daemon.vaultDir})`,
  );
  console.log(`[notesmax-sync] reachable URLs: ${discoverUrls(daemon.server.port).join(", ") || "localhost only"}`);
}
