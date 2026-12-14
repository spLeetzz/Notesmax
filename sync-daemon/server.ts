import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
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
  /**
   * Ms epoch at which this credential expires (90 days after pairing).
   * Optional only for backward compatibility: devices stored before
   * expiry was introduced have no expiresAtMs on disk and are backfilled
   * with one on load (see createSyncDaemon); they no longer never-expire.
   */
  expiresAtMs?: number;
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

interface PageIndexEntry {
  mtimeMs: number;
  sizeBytes: number;
  sha256: string;
  collection: string;
  name: string;
  title: string;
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
  /** Total failed attempts against this pending pair, across all IPs. */
  totalFailures: number;
}

interface SyncSettings {
  shareAiOnPair: boolean;
}

const SYNC_META_DIR = ".notesmax-sync";
const LEGACY_SYNC_META_DIR = ".omawrite-sync";
const DEFAULT_PORT = 47821;
const PAIR_TTL_MS = 5 * 60 * 1000;
const DEVICE_TTL_MS = 90 * 24 * 60 * 60 * 1000;
const PAIR_MAX_FAILED_ATTEMPTS = 5;
const PAIR_LOCKOUT_MS = 60 * 1000;
const PAIR_MAX_TOTAL_FAILED_ATTEMPTS = 20;
const HISTORY_KEEP_NEWEST = 10;
const HISTORY_RECENT_WINDOW_MS = 24 * 60 * 60 * 1000;
const HISTORY_RECENT_MIN_GAP_MS = 60 * 1000;
const HISTORY_OLD_MIN_GAP_MS = 24 * 60 * 60 * 1000;
const HISTORY_VERSION_LIMIT = 200;
const DEFAULT_RECONCILE_INTERVAL_MS = 5000;
const DEVICE_LAST_SEEN_PERSIST_MIN_ADVANCE_MS = 60_000;
const GLOBAL_MAX_REQUEST_BODY_BYTES = 32 * 1024 * 1024;
const PAIR_MAX_BODY_BYTES = 8 * 1024;
const PAGE_MAX_BODY_BYTES = 4 * 1024 * 1024;
const CLIPBOARD_MAX_BODY_BYTES = 20 * 1024 * 1024;
const SMALL_JSON_MAX_BODY_BYTES = 64 * 1024;
const TOMBSTONE_RETENTION_MS = 30 * 24 * 60 * 60 * 1000;

export function sha256Hex(input: string): string {
  return createHash("sha256").update(input, "utf8").digest("hex");
}

function sha1Hex(input: string): string {
  return createHash("sha1").update(input, "utf8").digest("hex");
}

// Weak validator for GET /api/vault: sha256 hex over (a) the "path:sha256;"
// page entries in response order, (b) sorted "path:deletedAtMs;" tombstone
// entries, and (c) sorted collection names. Tombstones/collections are
// folded in because a tombstone-only change (delete/adopt/GC) or a
// collection create/delete leaves the page list unchanged, and a pages-only
// ETag would let a client's If-None-Match 304 keep stale tombstones/
// collections forever. listPages() already carries each page's sha256 from
// the in-memory index, and tombstones/collections are already in memory /
// already listed for the response, so this adds no file reads.
function vaultEtagHex(
  pages: PageManifest[],
  tombstones: Record<string, number>,
  collections: string[],
): string {
  const tombstonePart = Object.entries(tombstones)
    .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
    .map(([path, deletedAtMs]) => `${path}:${deletedAtMs};`)
    .join("");
  const collectionPart = [...collections]
    .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))
    .map((name) => `${name};`)
    .join("");
  return sha256Hex(
    `${pages.map((p) => `${p.path}:${p.sha256};`).join("")}|${tombstonePart}|${collectionPart}`,
  );
}

// If-None-Match may carry a comma-separated list; an entry matches when
// it denotes the current validator with or without the W/ prefix/quotes.
function ifNoneMatchMatches(header: string | null, currentHex: string): boolean {
  if (!header?.trim()) return false;
  for (const rawEntry of header.split(",")) {
    const entry = rawEntry.trim();
    if (entry === "*") return true;
    const hex = entry.replace(/^W\//i, "").replace(/^"|"$/g, "");
    if (hex === currentHex) return true;
  }
  return false;
}

function timingSafeStringEqual(a: string, b: string): boolean {
  const aBuf = Buffer.from(a, "utf8");
  const bBuf = Buffer.from(b, "utf8");
  if (aBuf.length !== bBuf.length) return false;
  return timingSafeEqual(aBuf, bBuf);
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

// Per-route pre-body-parse cap check on Content-Length, fail-closed: a
// missing or unparseable header (e.g. chunked transfer) counts as exceeding
// the cap. Our clients always send Content-Length (Qt fixed-length bodies;
// Android setFixedLengthStreamingMode), so this only rejects non-conforming
// clients. The global Bun.serve maxRequestBodySize remains a backstop.
function contentLengthExceeds(req: Request, limitBytes: number): boolean {
  const raw = req.headers.get("content-length")?.trim();
  if (!raw) return true;
  const parsed = Number(raw);
  return !Number.isFinite(parsed) || parsed < 0 || parsed > limitBytes;
}

function isVanishedFileError(e: unknown): boolean {
  if (typeof e !== "object" || e === null || !("code" in e)) return false;
  const code = (e as { code?: unknown }).code;
  return code === "ENOENT" || code === "ENOTDIR";
}

function isLocalAddress(addr: string | undefined): boolean {
  if (!addr) return false;
  return addr === "127.0.0.1" || addr === "::1" || addr === "::ffff:127.0.0.1";
}

function discoveredHostIps(): string[] {
  const ifaces = networkInterfaces();
  const lan: string[] = [];
  const tailscale: string[] = [];

  for (const [name, addrs] of Object.entries(ifaces)) {
    if (!addrs) continue;
    for (const info of addrs) {
      if (info.family !== "IPv4" || info.internal) continue;
      const ip = info.address;
      if (name.startsWith("tailscale") || ip.startsWith("100.")) {
        tailscale.push(ip);
      } else if (
        ip.startsWith("192.168.") ||
        ip.startsWith("10.") ||
        /^172\.(1[6-9]|2\d|3[01])\./.test(ip)
      ) {
        lan.push(ip);
      }
    }
  }

  return [...new Set([...lan, ...tailscale])];
}

function discoverUrls(port: number, tlsEnabled = false): string[] {
  const scheme = tlsEnabled ? "https" : "http";
  return discoveredHostIps().map((ip) => `${scheme}://${ip}:${port}`);
}

function isAllowedLocalHost(req: Request): boolean {
  const hostHeader = req.headers.get("host")?.trim();
  if (!hostHeader) return false;
  // Exact match on the raw Host header (no URL parsing/normalisation to
  // disagree with downstream routing): loopback hosts only, optional
  // numeric port. Behind a localhost reverse proxy (tailscale
  // serve/funnel) every remote client arrives loopback-sourced carrying
  // a *.ts.net or LAN-IP Host, so allowing those would nullify this
  // guard; desktop callers use 127.0.0.1 and are unaffected.
  return /^(localhost|127\.0\.0\.1|\[::1\])(:\d+)?$/i.test(hostHeader);
}

function parseReconcileIntervalMs(raw: string | undefined): number {
  if (raw === undefined || raw.trim() === "") return DEFAULT_RECONCILE_INTERVAL_MS;
  const parsed = Number(raw);
  if (!Number.isFinite(parsed) || parsed < 0) {
    console.warn(
      `[notesmax-sync] WARNING: ignoring invalid NOTESMAX_RECONCILE_MS=${JSON.stringify(raw)}; using ${DEFAULT_RECONCILE_INTERVAL_MS}ms`,
    );
    return DEFAULT_RECONCILE_INTERVAL_MS;
  }
  return Math.floor(parsed);
}

interface TlsConfig {
  enabled: boolean;
  cert?: Buffer;
  key?: Buffer;
}

function resolveTlsConfig(): TlsConfig {
  const certPath = process.env.NOTESMAX_TLS_CERT?.trim() || "";
  const keyPath = process.env.NOTESMAX_TLS_KEY?.trim() || "";
  if (!certPath && !keyPath) return { enabled: false };
  // Fail closed: opting into TLS via either variable must never silently
  // downgrade to plaintext. Unparseable cert/key material is rejected when
  // Bun.serve constructs the TLS listener during startup, which also throws.
  if (!certPath || !keyPath) {
    const missing = !certPath ? "NOTESMAX_TLS_CERT" : "NOTESMAX_TLS_KEY";
    throw new Error(
      `[notesmax-sync] TLS misconfiguration: ${missing} is not set (both NOTESMAX_TLS_CERT and NOTESMAX_TLS_KEY must be set to enable TLS)`,
    );
  }
  try {
    return {
      enabled: true,
      cert: readFileSync(certPath),
      key: readFileSync(keyPath),
    };
  } catch (e) {
    throw new Error(
      `[notesmax-sync] TLS misconfiguration: could not read NOTESMAX_TLS_CERT/NOTESMAX_TLS_KEY files (${e instanceof Error ? e.message : String(e)})`,
    );
  }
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
    // Payload goes over stdin, never argv: the pair token must not be
    // visible to other local UIDs via /proc/<pid>/cmdline. With no input
    // operand qrencode reads stdin; output is still PNG on stdout.
    const proc = Bun.spawnSync(["qrencode", "-t", "PNG", "-s", "8", "-m", "2", "-o", "-"], {
      stdin: Buffer.from(text, "utf8"),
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
  // Restrictive umask before any file/directory creation below (and in
  // request handlers) so new vault/meta/history files are never created
  // group/world-readable; explicit modes below are belt-and-braces.
  process.umask(0o077);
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

  const reconcileIntervalMs = parseReconcileIntervalMs(process.env.NOTESMAX_RECONCILE_MS);
  const tlsConfig = resolveTlsConfig();
  const tlsEnabled = tlsConfig.enabled;

  mkdirSync(vaultDir, { recursive: true });
  // One-time carry-over of paired devices/settings from the old meta dir name.
  const legacyMetaDir = join(vaultDir, LEGACY_SYNC_META_DIR);
  if (!existsSync(metaDir) && existsSync(legacyMetaDir)) {
    renameSync(legacyMetaDir, metaDir);
  }
  mkdirSync(metaDir, { recursive: true, mode: 0o700 });

  // Startup permission sweep for pre-existing trees created before the
  // restrictive umask/explicit modes above: metaDir -> 0700, and under
  // historyDir every directory -> 0700 and every file -> 0600. Best
  // effort per entry: missing/unreadable/vanished entries are skipped
  // and must never prevent startup.
  try {
    if (existsSync(metaDir)) chmodSync(metaDir, 0o700);
  } catch {
    // Best-effort sweep.
  }
  const sweepHistoryDir = (dir: string): void => {
    let names: string[];
    try {
      names = readdirSync(dir);
    } catch {
      return;
    }
    for (const name of names) {
      const entryPath = join(dir, name);
      try {
        const st = statSync(entryPath);
        if (st.isDirectory()) {
          try {
            chmodSync(entryPath, 0o700);
          } catch {
            // Best-effort per entry.
          }
          sweepHistoryDir(entryPath);
        } else if (st.isFile()) {
          try {
            chmodSync(entryPath, 0o600);
          } catch {
            // Best-effort per entry.
          }
        }
      } catch {
        // Vanished/unreadable entry: skip it.
      }
    }
  };
  try {
    if (existsSync(historyDir)) {
      try {
        chmodSync(historyDir, 0o700);
      } catch {
        // Best-effort sweep.
      }
      sweepHistoryDir(historyDir);
    }
  } catch {
    // Best-effort sweep.
  }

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
    // Mode at creation (not chmod-after-write) so the tmp file is never
    // briefly group/world-readable; the post-write chmod stays for
    // secret files as belt-and-braces (e.g. a tmp-name collision, where
    // the creation mode would not apply to the pre-existing file).
    writeFileSync(tmp, JSON.stringify(data, null, 2) + "\n", { encoding: "utf8", mode: 0o600 });
    if (secret) chmodSync(tmp, 0o600);
    renameSync(tmp, filePath);
  }

  let devices: PairedDevice[] = loadJson<PairedDevice[]>(devicesFile, []);

  // Legacy backfill: devices paired before expiry existed were stored
  // without expiresAtMs and never expired. Stamp them now — createdAtMs
  // + 90d when createdAtMs is a sane (finite, positive) number, else
  // now + 90d — and persist once if any device was stamped. A device
  // whose createdAtMs + 90d is already in the past expires on its next
  // authenticate() and must re-pair once; that is the intended end of
  // the legacy never-expire rule.
  if (Array.isArray(devices)) {
    const backfillNowMs = Date.now();
    let stampedLegacyDevice = false;
    for (const device of devices) {
      if (!device || typeof device !== "object") continue;
      if (typeof device.expiresAtMs === "number" && Number.isFinite(device.expiresAtMs)) continue;
      const createdAtMs = device.createdAtMs;
      device.expiresAtMs =
        typeof createdAtMs === "number" && Number.isFinite(createdAtMs) && createdAtMs > 0
          ? createdAtMs + DEVICE_TTL_MS
          : backfillNowMs + DEVICE_TTL_MS;
      stampedLegacyDevice = true;
    }
    if (stampedLegacyDevice) {
      try {
        saveJson(devicesFile, devices, true);
      } catch (e) {
        console.error(
          `[notesmax-sync] failed to persist legacy device expiry backfill: ${e instanceof Error ? e.message : String(e)}`,
        );
      }
    }
  }
  let tombstones: Record<string, number> = loadJson<Record<string, number>>(tombstonesFile, {});
  let manifest: Record<string, string> = loadJson<Record<string, string>>(manifestFile, {});
  let settings: SyncSettings = loadJson<SyncSettings>(settingsFile, { shareAiOnPair: false });
  // In-memory page index keyed by relPath; populated lazily by listPages().
  const pageIndex = new Map<string, PageIndexEntry>();
  let pendingPair: PendingPair | null = null;
  const pairAttemptsByIp = new Map<
    string,
    { failures: number; lockedUntilMs: number; lastAttemptMs: number }
  >();

  function prunePairAttempts(nowMs: number) {
    for (const [ip, state] of pairAttemptsByIp) {
      if (
        (state.lockedUntilMs > 0 && state.lockedUntilMs <= nowMs) ||
        (state.lockedUntilMs === 0 && nowMs - state.lastAttemptMs > PAIR_LOCKOUT_MS)
      ) {
        pairAttemptsByIp.delete(ip);
      }
    }
  }

  const clipboard = new ClipboardBridge(
    options.enableSystemClipboard ?? true,
    options.clipboardProvider,
    join(metaDir, "clipboard.json"),
  );

  // Device set and per-device lastSeenMs as last written to devices.json
  // (seeded from the loaded file, so a fresh daemon does not rewrite it on
  // the first request). authenticate() updates lastSeenMs in memory on every
  // request, but persistDevices() only rewrites the file when the device set
  // changed or some lastSeenMs advanced at least
  // DEVICE_LAST_SEEN_PERSIST_MIN_ADVANCE_MS since the last write; pair/revoke
  // pass force=true for a synchronous save.
  let persistedDeviceIds = new Set(devices.map((d) => d.id));
  let lastPersistedLastSeenByDevice: Map<string, number> = new Map(
    devices.map((d) => [d.id, d.lastSeenMs] as const),
  );

  function persistDevices(force = false) {
    if (!force) {
      const setChanged =
        persistedDeviceIds.size !== devices.length ||
        devices.some((d) => !persistedDeviceIds.has(d.id));
      const lastSeenAdvanced = devices.some((d) => {
        const persistedMs = lastPersistedLastSeenByDevice.get(d.id);
        return (
          persistedMs === undefined ||
          d.lastSeenMs - persistedMs >= DEVICE_LAST_SEEN_PERSIST_MIN_ADVANCE_MS
        );
      });
      if (!setChanged && !lastSeenAdvanced) return;
    }
    saveJson(devicesFile, devices, true);
    persistedDeviceIds = new Set(devices.map((d) => d.id));
    lastPersistedLastSeenByDevice = new Map(devices.map((d) => [d.id, d.lastSeenMs] as const));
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

  // Directory listings stay authoritative for new/deleted pages, and every
  // scanned file is re-stat'ed; only files whose (mtimeMs, size) changed
  // since their pageIndex snapshot are re-read/re-hashed (title extraction
  // rides along on that read). Daemon-mediated writes evict their entry
  // (rememberPage/forgetPage), so the index cannot mask our own writes even
  // on filesystems with coarse timestamps. The on-disk manifest stores only
  // sha256 (no mtime/title), so it cannot serve as this index; it remains
  // the reconciler's source of truth and is rebuilt from listPages() here.
  function listPages(): PageManifest[] {
    const pages: PageManifest[] = [];
    const seen = new Set<string>();
    for (const collection of listCollections()) {
      const colDir = join(vaultDir, collection);
      for (const entry of readdirSync(colDir, { withFileTypes: true })) {
        if (!entry.isFile() || entry.name.startsWith(".") || !entry.name.endsWith(".md")) continue;
        const relPath = `${collection}/${entry.name}`;
        seen.add(relPath);
        const abs = join(colDir, entry.name);
        let st: ReturnType<typeof statSync>;
        try {
          st = statSync(abs);
        } catch (e) {
          if (isVanishedFileError(e)) {
            pageIndex.delete(relPath);
            continue;
          }
          throw e;
        }
        const cached = pageIndex.get(relPath);
        if (cached && cached.mtimeMs === st.mtimeMs && cached.sizeBytes === st.size) {
          pages.push({
            path: relPath,
            collection,
            name: entry.name,
            title: cached.title,
            updatedAtMs: Math.round(st.mtimeMs),
            sha256: cached.sha256,
            size: st.size,
          });
          continue;
        }
        let content: string;
        try {
          content = readFileSync(abs, "utf8");
        } catch (e) {
          if (isVanishedFileError(e)) {
            pageIndex.delete(relPath);
            continue;
          }
          throw e;
        }
        const sha256 = sha256Hex(content);
        const title = extractTitle(entry.name, content);
        pageIndex.set(relPath, {
          mtimeMs: st.mtimeMs,
          sizeBytes: st.size,
          sha256,
          collection,
          name: entry.name,
          title,
        });
        pages.push({
          path: relPath,
          collection,
          name: entry.name,
          title,
          updatedAtMs: Math.round(st.mtimeMs),
          sha256,
          size: st.size,
        });
      }
    }
    for (const relPath of pageIndex.keys()) {
      if (!seen.has(relPath)) pageIndex.delete(relPath);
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
      if (names.length <= HISTORY_KEEP_NEWEST) return;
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
      // Time-thinning relative to the newest version: keep the newest 10,
      // then keep a version only if it is at least 60s older than the last
      // kept newer one (for versions within 24h of the newest) or at least
      // 24h older (for older versions), up to the hard cap.
      const newestMs = entries[0]?.updatedAtMs ?? 0;
      const keepNames = new Set<string>();
      let lastKeptMs: number | null = null;
      for (const entry of entries) {
        if (keepNames.size >= HISTORY_VERSION_LIMIT) break;
        if (keepNames.size < HISTORY_KEEP_NEWEST || lastKeptMs === null) {
          keepNames.add(entry.name);
          lastKeptMs = entry.updatedAtMs;
          continue;
        }
        const minGapMs =
          newestMs - entry.updatedAtMs <= HISTORY_RECENT_WINDOW_MS
            ? HISTORY_RECENT_MIN_GAP_MS
            : HISTORY_OLD_MIN_GAP_MS;
        if (lastKeptMs - entry.updatedAtMs >= minGapMs) {
          keepNames.add(entry.name);
          lastKeptMs = entry.updatedAtMs;
        }
      }
      for (const entry of entries) {
        if (keepNames.has(entry.name)) continue;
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
        writeFileSync(tmp, content, { encoding: "utf8", mode: 0o600 });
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
    // Evict so the next listPages() re-reads the file we just wrote instead
    // of trusting a pre-write (mtimeMs, size) snapshot.
    pageIndex.delete(relPath);
    persistManifest();
  }

  function forgetPage(relPath: string) {
    pageIndex.delete(relPath);
    if (relPath in manifest) {
      delete manifest[relPath];
      persistManifest();
    }
  }

  // Reconciler: manifest is the last-known page -> sha256 map. Runs once at
  // startup and, unless NOTESMAX_RECONCILE_MS=0, periodically thereafter to
  // pick up external edits/deletes/renames made directly on disk while the
  // daemon is running. A manifest path missing on disk with no tombstone was
  // deleted on disk (while down or while running), so mint a tombstone to
  // propagate the delete and stop phones resurrecting the page. If its sha
  // matches exactly one untracked file on disk it was renamed instead, so
  // adopt the new path silently. Untracked files are adopted into the rebuilt
  // manifest. `snapshotChangedFiles` is false only for the legacy startup-only
  // pass when periodic reconcile is disabled (NOTESMAX_RECONCILE_MS=0), keeping
  // that startup behaviour identical. Must never prevent startup or crash the
  // daemon: failures are logged and retried on the next pass.
  function reconcileManifestWithDisk(snapshotChangedFiles = false) {
    try {
      const previous = manifest;
      const onDisk = new Map<string, string>();
      for (const page of listPages()) {
        onDisk.set(page.path, page.sha256);
      }

      if (snapshotChangedFiles) {
        for (const [relPath, sha] of onDisk) {
          const previousSha = previous[relPath];
          if (previousSha !== undefined && previousSha !== sha) {
            // Snapshot semantics (direction matters): store the CURRENT
            // post-edit disk bytes BEFORE the manifest below moves to the new
            // sha. This is the opposite direction from the API PUT/DELETE/
            // restore paths, which version-store the outgoing pre-edit bytes
            // before overwriting. By the time an external edit is observed
            // here the pre-edit bytes are already gone from disk: for desktop
            // writes they come from the desktop's own snapshot hook, and for
            // external editors this versions every observed state and never
            // loses the current one.
            storeCurrentVersion(relPath);
          }
        }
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
      let tombstonesChanged = false;
      for (const [relPath, sha] of Object.entries(previous)) {
        if (onDisk.has(relPath) || relPath in tombstones) continue;
        const candidates = (untrackedBySha.get(sha) || []).filter((candidate) => !claimed.has(candidate));
        if (candidates.length === 1 && candidates[0]) {
          claimed.add(candidates[0]);
          // Adopted at the new path (same unique sha): tombstone the old
          // path too, so phones treat it as deleted/moved instead of
          // resurrecting it later as a local-only page. Only here, where
          // the missing entry was actually consumed as this adoption.
          tombstones[relPath] = now;
          tombstonesChanged = true;
        } else {
          tombstones[relPath] = now;
          tombstonesChanged = true;
        }
      }

      const rebuilt: Record<string, string> = {};
      for (const [relPath, sha] of onDisk) {
        rebuilt[relPath] = sha;
        // A page present on disk supersedes a tombstone for the same path
        // (e.g. recreated on disk after an external delete).
        if (snapshotChangedFiles && relPath in tombstones) {
          delete tombstones[relPath];
          tombstonesChanged = true;
        }
      }

      // GC: drop tombstones older than the retention window. Runs after
      // mint/adopt above so an expired tombstone still suppresses a fresh
      // mint for its (already rebuilt-away) manifest path in this pass.
      const tombstoneCutoffMs = now - TOMBSTONE_RETENTION_MS;
      for (const [relPath, deletedAtMs] of Object.entries(tombstones)) {
        if (deletedAtMs < tombstoneCutoffMs) {
          delete tombstones[relPath];
          tombstonesChanged = true;
        }
      }

      const manifestChanged =
        Object.keys(rebuilt).length !== Object.keys(previous).length ||
        Object.entries(rebuilt).some(([relPath, sha]) => previous[relPath] !== sha);
      manifest = rebuilt;
      // Only rewrite on actual change: this pass runs every
      // DEFAULT_RECONCILE_INTERVAL_MS, and an unconditional rewrite would
      // churn manifest.json/tombstones.json (and their mtimes) forever.
      if (manifestChanged) persistManifest();
      if (tombstonesChanged) persistTombstones();
    } catch (e) {
      console.error(
        `[notesmax-sync] reconcile pass failed, will retry on next pass: ${e instanceof Error ? e.message : String(e)}`,
      );
    }
  }

  function authenticate(req: Request): PairedDevice | null {
    const auth = req.headers.get("authorization") || "";
    if (!auth.startsWith("Bearer ")) return null;
    const token = auth.slice(7).trim();
    if (!token) return null;
    const hash = sha256Hex(token);
    // Full scan with no early exit: every device hash is compared in
    // constant time regardless of whether an earlier device matched.
    let dev: PairedDevice | null = null;
    for (const candidate of devices) {
      if (timingSafeStringEqual(candidate.tokenHash, hash)) dev = candidate;
    }
    if (dev) {
      const nowMs = Date.now();
      // Expired credentials are rejected and removed for good. Devices
      // paired before expiry existed are backfilled with an expiry on
      // load (see createSyncDaemon), so an undefined expiresAtMs here
      // is only a defensive fallback and stays non-expiring.
      if (typeof dev.expiresAtMs === "number" && nowMs >= dev.expiresAtMs) {
        const expiredId = dev.id;
        devices = devices.filter((d) => d.id !== expiredId);
        persistDevices(true);
        return null;
      }
      dev.lastSeenMs = nowMs;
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

  // Reconcile manifest/tombstones with pages deleted or renamed on disk while
  // down. When the periodic reconciler is enabled this startup pass is that
  // same pass (including changed-file snapshots); when disabled
  // (NOTESMAX_RECONCILE_MS=0) it stays exactly the legacy one-shot startup pass.
  reconcileManifestWithDisk(reconcileIntervalMs > 0);

  const server = Bun.serve({
    hostname: options.host || process.env.NOTESMAX_SYNC_HOST || process.env.OMAWRITE_SYNC_HOST || "0.0.0.0",
    port: options.port ?? Number(process.env.NOTESMAX_SYNC_PORT || process.env.OMAWRITE_SYNC_PORT || DEFAULT_PORT),
    ...(tlsEnabled ? { tls: { cert: tlsConfig.cert!, key: tlsConfig.key! } } : {}),
    maxRequestBodySize: GLOBAL_MAX_REQUEST_BODY_BYTES,
    async fetch(req, srv) {
      const url = new URL(req.url);
      const pathname = url.pathname;
      const clientIp = srv.requestIP(req)?.address;

      // Local-only admin endpoints for Desktop Notesmax
      if (pathname.startsWith("/local/")) {
        if (!isLocalAddress(clientIp)) {
          return json({ error: "Local access only" }, 403);
        }
        // The loopback check above collapses behind a localhost reverse
        // proxy (e.g. tailscale serve), where every client looks local.
        // These header checks run before routing for every /local request:
        // a missing/unrecognized Host, a cross-site browser request, or a
        // POST without a JSON content type is rejected. Desktop (Qt)
        // callers send none of Origin/Sec-Fetch-Site and set
        // Content-Type: application/json on POSTs, so they are unaffected.
        if (!isAllowedLocalHost(req)) {
          return json({ error: "Invalid Host header" }, 403);
        }
        const secFetchSite = req.headers.get("sec-fetch-site")?.trim().toLowerCase();
        if (
          (req.headers.get("origin") !== null || secFetchSite) &&
          secFetchSite !== "none" &&
          secFetchSite !== "same-origin"
        ) {
          return json({ error: "Cross-site request rejected" }, 403);
        }
        if (
          req.method === "POST" &&
          !(req.headers.get("content-type") || "").toLowerCase().includes("application/json")
        ) {
          return json({ error: "Content-Type must be application/json" }, 403);
        }

        if (req.method === "GET" && pathname === "/local/status") {
          return json({
            ok: true,
            port: srv.port,
            host: hostname(),
            vaultDir,
            clipboardProvider: clipboard.providerName,
            urls: discoverUrls(srv.port, tlsEnabled),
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
          pendingPair = { token, shortCode, expiresAtMs, totalFailures: 0 };
          const urls = discoverUrls(srv.port, tlsEnabled);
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
          if (contentLengthExceeds(req, SMALL_JSON_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
          const body = (await req.json().catch(() => ({}))) as Partial<SyncSettings>;
          if (typeof body.shareAiOnPair === "boolean") {
            settings.shareAiOnPair = body.shareAiOnPair;
            persistSettings();
          }
          return json({ ok: true, shareAiOnPair: settings.shareAiOnPair });
        }

        if (req.method === "POST" && pathname === "/local/devices/revoke-all") {
          const removed = devices.length;
          devices = [];
          persistDevices(true);
          return json({ ok: true, removed });
        }

        if (req.method === "DELETE" && pathname.startsWith("/local/devices/")) {
          const id = decodeURIComponent(pathname.slice("/local/devices/".length));
          const before = devices.length;
          devices = devices.filter((d) => d.id !== id);
          if (devices.length !== before) persistDevices(true);
          return json({ ok: true, removed: devices.length !== before });
        }

        return json({ error: "Not found" }, 404);
      }

      // Pairing endpoint (consumes short-lived QR pairToken OR manual LAN shortCode)
      if (req.method === "POST" && pathname === "/api/pair") {
        if (contentLengthExceeds(req, PAIR_MAX_BODY_BYTES)) {
          return json({ error: "Request body too large" }, 413);
        }
        const pairIp = clientIp || "unknown";
        const pairNowMs = Date.now();
        prunePairAttempts(pairNowMs);
        const pairAttempt = pairAttemptsByIp.get(pairIp);
        if (pairAttempt && pairAttempt.lockedUntilMs > pairNowMs) {
          return json({ error: "Too many attempts — try again shortly" }, 429);
        }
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
        const tokenMatches =
          providedToken.length > 0 && timingSafeStringEqual(providedToken, pendingPair.token);
        const codeMatches =
          normalizedProvided.length === 6 &&
          timingSafeStringEqual(normalizedProvided, normalizedExpected);
        if (!tokenMatches && !codeMatches) {
          // Global budget for this pendingPair, across all IPs (in
          // addition to the per-IP lockout below): once exhausted the
          // pending pair is invalidated, so rotating IPs cannot keep
          // guessing against the same short code/token indefinitely.
          // A new pair can only be minted locally (/local/pair-qr), so
          // an attacker cannot reset this counter.
          const failedPair = pendingPair;
          failedPair.totalFailures += 1;
          if (failedPair.totalFailures >= PAIR_MAX_TOTAL_FAILED_ATTEMPTS) {
            pendingPair = null;
          }
          const state =
            pairAttemptsByIp.get(pairIp) ??
            { failures: 0, lockedUntilMs: 0, lastAttemptMs: pairNowMs };
          state.failures += 1;
          state.lastAttemptMs = pairNowMs;
          if (state.failures >= PAIR_MAX_FAILED_ATTEMPTS) {
            state.lockedUntilMs = pairNowMs + PAIR_LOCKOUT_MS;
            state.failures = 0;
          }
          pairAttemptsByIp.set(pairIp, state);
          return json({ error: "Invalid pairing token or code." }, 401);
        }
        pairAttemptsByIp.delete(pairIp);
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
          expiresAtMs: now + DEVICE_TTL_MS,
        };
        devices.push(device);
        persistDevices(true);

        // One-shot sharing: the key goes out exactly once per explicit
        // desktop opt-in. Consume the flag in finally so the null
        // (no/unusable AI config on disk) and throw (unreadable conf)
        // paths cannot leave it armed for a later pairing; a read
        // failure just pairs without AI config instead of failing a
        // pairing whose device token was already minted and persisted.
        const shouldShareAiOnPair = settings.shareAiOnPair;
        let aiConfig: ReturnType<typeof readNotesmaxAiConfig> = null;
        try {
          aiConfig = shouldShareAiOnPair ? readNotesmaxAiConfig(notesmaxConfPath) : null;
        } catch {
          aiConfig = null;
        } finally {
          if (shouldShareAiOnPair) {
            settings.shareAiOnPair = false;
            try {
              persistSettings();
            } catch (e) {
              console.error(
                `[notesmax-sync] failed to persist shareAiOnPair consumption: ${e instanceof Error ? e.message : String(e)}`,
              );
            }
          }
        }
        return json({
          deviceId,
          deviceToken,
          host: hostname(),
          urls: discoverUrls(srv.port, tlsEnabled),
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

        if (req.method === "GET" && pathname === "/api/clipboard") {
          const item = clipboard.getLatest();
          const sinceSha = url.searchParams.get("sinceSha") || "";
          if (!item || (sinceSha && item.sha256 === sinceSha)) {
            return json({ changed: false, item: null });
          }
          return json({ changed: true, item });
        }

        if (req.method === "PUT" && pathname === "/api/clipboard") {
          if (contentLengthExceeds(req, CLIPBOARD_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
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
          const pages = listPages();
          const collections = listCollections();
          const etagHex = vaultEtagHex(pages, tombstones, collections);
          const etag = `W/"${etagHex}"`;
          const cacheHeaders = {
            ETag: etag,
            "Cache-Control": "private, must-revalidate",
          };
          if (ifNoneMatchMatches(req.headers.get("if-none-match"), etagHex)) {
            return new Response(null, { status: 304, headers: cacheHeaders });
          }
          return new Response(
            JSON.stringify({
              collections,
              pages,
              tombstones,
              serverTimeMs: Date.now(),
            }),
            {
              status: 200,
              headers: {
                ...cacheHeaders,
                "Content-Type": "application/json; charset=utf-8",
              },
            },
          );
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

        if (req.method === "POST" && pathname === "/api/page/rename") {
          if (contentLengthExceeds(req, PAGE_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
          const body = (await req.json().catch(() => null)) as
            | { from?: string; to?: string; baseSha256?: string; fromSha256?: string; force?: boolean }
            | null;
          const fromRaw = body?.from;
          const toRaw = body?.to;
          const fromRel = normalizePagePath(typeof fromRaw === "string" ? fromRaw : "");
          const toRel = normalizePagePath(typeof toRaw === "string" ? toRaw : "");
          if (!fromRel || !toRel) return json({ error: "Invalid page path" }, 400);
          if (fromRel === toRel) {
            return json({ error: "Source and target are the same" }, 400);
          }
          const fromAbs = resolveInsideVault(fromRel);
          const toAbs = resolveInsideVault(toRel);
          if (!existsSync(fromAbs)) return json({ error: "Page not found" }, 404);

          const sourceContent = readFileSync(fromAbs, "utf8");
          const sourceSha256 = sha256Hex(sourceContent);

          // Source CAS (opt-in): when the caller supplies fromSha256 it must
          // match the source's current sha, mirroring the target baseSha256
          // check below and PUT's conflict shape. Absent fromSha256 keeps
          // the previous unconditional behaviour (existing callers).
          if (body?.fromSha256 !== undefined && body.fromSha256 !== sourceSha256) {
            const st = statSync(fromAbs);
            return json(
              {
                conflict: true,
                path: fromRel,
                serverContent: sourceContent,
                serverSha256: sourceSha256,
                serverUpdatedAtMs: Math.round(st.mtimeMs),
              },
              409,
            );
          }

          const targetExists = existsSync(toAbs);
          if (targetExists && !body?.force) {
            const targetContent = readFileSync(toAbs, "utf8");
            const targetSha256 = sha256Hex(targetContent);
            // Mirror PUT conflict semantics for the target: overwriting is
            // allowed only when the caller based the rename on the target's
            // current sha (baseSha256), otherwise this existing target is a
            // conflict unless force is set.
            const expectedBase = typeof body?.baseSha256 === "string" ? body.baseSha256 : "";
            if (targetSha256 !== expectedBase) {
              const st = statSync(toAbs);
              return json(
                {
                  conflict: true,
                  path: toRel,
                  serverContent: targetContent,
                  serverSha256: targetSha256,
                  serverUpdatedAtMs: Math.round(st.mtimeMs),
                },
                409,
              );
            }
          }

          // Version-store outgoing bytes first so the rename (and a forced
          // overwrite of the target) is undoable, mirroring PUT/DELETE.
          storeCurrentVersion(fromRel);
          if (targetExists) storeCurrentVersion(toRel);

          mkdirSync(dirname(toAbs), { recursive: true });
          // Rename creates no tmp file (it moves the source in place,
          // keeping its mode); tighten the target to match PUT/restore.
          renameSync(fromAbs, toAbs);
          try {
            chmodSync(toAbs, 0o600);
          } catch {
            // Best-effort permissions.
          }

          // Carry history to the new path: rename the per-page history dir,
          // or merge it into the target's when both exist (including the
          // forced-overwrite snapshot just stored). History filenames are
          // timestamp+sha256, so a colliding filename is identical content
          // and is left in place to be removed with the source dir.
          try {
            const fromHistoryDir = historyDirFor(fromRel);
            const toHistoryDir = historyDirFor(toRel);
            if (existsSync(fromHistoryDir)) {
              if (!existsSync(toHistoryDir)) {
                renameSync(fromHistoryDir, toHistoryDir);
              } else {
                for (const name of readdirSync(fromHistoryDir)) {
                  const destPath = join(toHistoryDir, name);
                  if (!existsSync(destPath)) renameSync(join(fromHistoryDir, name), destPath);
                }
                rmSync(fromHistoryDir, { recursive: true, force: true });
              }
              pruneHistory(toHistoryDir);
            }
          } catch {
            // History carry is best-effort, like storeVersion.
          }

          pageIndex.delete(fromRel);
          pageIndex.delete(toRel);
          delete manifest[fromRel];
          manifest[toRel] = sourceSha256;
          persistManifest();

          const renamedAtMs = Date.now();
          tombstones[fromRel] = renamedAtMs;
          if (toRel in tombstones) delete tombstones[toRel];
          persistTombstones();

          const st = statSync(toAbs);
          return json({
            path: toRel,
            sha256: sourceSha256,
            updatedAtMs: Math.round(st.mtimeMs),
            conflict: false,
          });
        }

        if (req.method === "PUT" && pathname === "/api/page") {
          if (contentLengthExceeds(req, PAGE_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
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
          writeFileSync(tmp, body.content, { encoding: "utf8", mode: 0o600 });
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
          if (contentLengthExceeds(req, PAGE_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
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
          writeFileSync(tmp, restored, { encoding: "utf8", mode: 0o600 });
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

          // Optional DELETE CAS body {baseSha256}. Read as text first so a
          // bodyless DELETE (current Android client sends none) stays
          // backward compatible: only a present, non-empty body is parsed,
          // and only then is baseSha256 enforced. An empty body is not a
          // parse failure. Deliberately no contentLengthExceeds() pre-check
          // here: that helper rejects a missing Content-Length, which is
          // exactly what bodyless DELETEs carry; the size cap is applied to
          // the read bytes instead (Bun's global body cap is the backstop).
          let hasBaseSha256 = false;
          let baseSha256: unknown;
          const rawBody = await req.text();
          if (Buffer.byteLength(rawBody, "utf8") > SMALL_JSON_MAX_BODY_BYTES) {
            return json({ error: "Request body too large" }, 413);
          }
          if (rawBody.trim()) {
            let parsedBody: unknown;
            try {
              parsedBody = JSON.parse(rawBody);
            } catch {
              return json({ error: "Invalid page payload" }, 400);
            }
            if (
              parsedBody !== null &&
              typeof parsedBody === "object" &&
              (parsedBody as { baseSha256?: unknown }).baseSha256 !== undefined
            ) {
              hasBaseSha256 = true;
              baseSha256 = (parsedBody as { baseSha256?: unknown }).baseSha256;
            }
          }

          if (hasBaseSha256 && existsSync(abs)) {
            const current = readFileSync(abs, "utf8");
            const currentSha = sha256Hex(current);
            if (baseSha256 !== currentSha) {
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
          if (contentLengthExceeds(req, SMALL_JSON_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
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
              pageIndex.delete(`${name}/${file}`);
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

  let reconcileTimer: ReturnType<typeof setInterval> | null = null;
  if (reconcileIntervalMs > 0) {
    reconcileTimer = setInterval(() => {
      reconcileManifestWithDisk(true);
    }, reconcileIntervalMs);
    (reconcileTimer as unknown as { unref?: () => void }).unref?.();
  }

  return {
    server,
    vaultDir,
    tlsEnabled,
    stop: () => {
      if (reconcileTimer !== null) {
        clearInterval(reconcileTimer);
        reconcileTimer = null;
      }
      clipboard.stop();
      server.stop(true);
    },
  };
}

if (import.meta.main) {
  const daemon = createSyncDaemon();
  const scheme = daemon.tlsEnabled ? "https" : "http";
  console.log(
    `[notesmax-sync] listening on ${scheme}://0.0.0.0:${daemon.server.port} (TLS ${daemon.tlsEnabled ? "on" : "off"}, vault: ${daemon.vaultDir})`,
  );
  console.log(
    `[notesmax-sync] reachable URLs: ${discoverUrls(daemon.server.port, daemon.tlsEnabled).join(", ") || "localhost only"}`,
  );
}
