import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { existsSync, lstatSync, mkdirSync, readdirSync, readFileSync, renameSync, rmSync, statSync, unlinkSync, writeFileSync, chmodSync } from "node:fs";
import { hostname, homedir, networkInterfaces } from "node:os";
import { basename, dirname, join, normalize, relative, resolve, sep } from "node:path";
import { ClipboardBridge, type ClipboardProvider } from "./clipboard";
import { DeviceStateStore, normalizeBatteryState, normalizeMediaState } from "./device-state";
import { DESKTOP_IDENTITY, EventHub, parseEventPollQuery } from "./events";
import { featureModules } from "./features/index";
import {
  contentLengthExceeds as featureContentLengthExceeds,
  FeatureRegistry,
  readBytesBody,
  readJsonBody,
  readTextBody,
  type FeatureContextInput,
  type FeatureScope,
} from "./features/registry";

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

// Cached GET /api/vault snapshot (everything except serverTimeMs, which is
// generated fresh per 200 response). See the cache state in createSyncDaemon.
interface VaultCacheSnapshot {
  pages: PageManifest[];
  collections: string[];
  tombstones: Record<string, number>;
  collectionTombstoneNames: string[];
  etagHex: string;
  generation: number;
  dirStamp: string;
  builtAtMs: number;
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
  /** Directory incoming phone->PC files land in (feature modules write here). */
  incomingDir?: string;
  /** sysfs power_supply root for the PC battery snapshot; null disables. */
  pcBatteryRoot?: string | null;
}

interface PendingPair {
  token: string;
  shortCode: string;
  expiresAtMs: number;
  /** Total failed attempts against this pending pair, across all IPs. */
  totalFailures: number;
  /**
   * QR payload minted for this pair. Stored so repeat /local/pair-qr
   * calls while unexpired return the existing payload instead of
   * replacing the pending pair and killing the first phone's pairing.
   */
  payload: string;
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
const HISTORY_MAX_AGE_MS = 30 * 24 * 60 * 60 * 1000;
const DEFAULT_RECONCILE_INTERVAL_MS = 5000;
const DEVICE_LAST_SEEN_PERSIST_MIN_ADVANCE_MS = 60_000;
const GLOBAL_MAX_REQUEST_BODY_BYTES = 32 * 1024 * 1024;
const PAIR_MAX_BODY_BYTES = 8 * 1024;
const PAGE_MAX_BODY_BYTES = 4 * 1024 * 1024;
const CLIPBOARD_MAX_BODY_BYTES = 20 * 1024 * 1024;
const SMALL_JSON_MAX_BODY_BYTES = 64 * 1024;
const TOMBSTONE_RETENTION_MS = 30 * 24 * 60 * 60 * 1000;
// Nested page paths (packet §2): collection + up to 6 folders + file.
const MAX_SEGMENTS = 8;
// Startup history sweep bounds: construction depth under historyDir is 2
// (per-page dir + version files); cap depth and total visited entries.
const SWEEP_HISTORY_MAX_DEPTH = 3;
const SWEEP_HISTORY_MAX_ENTRIES = 10000;

export function sha256Hex(input: string): string {
  return createHash("sha256").update(input, "utf8").digest("hex");
}

function sha1Hex(input: string): string {
  return createHash("sha1").update(input, "utf8").digest("hex");
}

// Weak validator for GET /api/vault: sha256 hex over (a) the "path:sha256;"
// page entries sorted by path, (b) sorted "path:deletedAtMs;" tombstone
// entries, (c) sorted collection names, and (d) sorted collection
// tombstone names. Pages are sorted by path (on a copy; response order is
// unchanged) so the ETag is stable regardless of the by-updatedAtMs
// response order. Tombstones/collections are folded in because a
// tombstone-only change (delete/adopt/GC) or a collection create/delete
// leaves the page list unchanged, and a pages-only ETag would let a
// client's If-None-Match 304 keep stale tombstones/collections forever.
// listPages() already carries each page's sha256 from the in-memory index,
// and tombstones/collections are already in memory / already listed for
// the response, so this adds no file reads.
function vaultEtagHex(
  pages: PageManifest[],
  tombstones: Record<string, number>,
  collections: string[],
  collectionTombstones: Record<string, number>,
): string {
  const pagePart = [...pages]
    .sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0))
    .map((p) => `${p.path}:${p.sha256};`)
    .join("");
  const tombstonePart = Object.entries(tombstones)
    .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
    .map(([path, deletedAtMs]) => `${path}:${deletedAtMs};`)
    .join("");
  const collectionPart = [...collections]
    .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))
    .map((name) => `${name};`)
    .join("");
  const collectionTombstonePart = Object.keys(collectionTombstones)
    .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))
    .map((name) => `${name};`)
    .join("");
  return sha256Hex(`${pagePart}|${tombstonePart}|${collectionPart}|${collectionTombstonePart}`);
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
  const parts = unified.split("/");
  // Nested grammar: collection + up to 6 folders + file (2..MAX_SEGMENTS).
  // Empty segments are rejected, not filtered: "Col//a.md" or a trailing
  // "/" must not silently alias a classic path. Root pages (1 segment) stay
  // rejected; resolveInsideVault remains the traversal backstop.
  if (parts.length < 2 || parts.length > MAX_SEGMENTS) return null;
  for (const part of parts) {
    if (!part || part === "." || part === ".." || part.startsWith(".")) return null;
    if (/[\\/:*?"<>|]/.test(part)) return null;
  }
  const last = parts[parts.length - 1];
  if (!last) return null;
  const fileName = last.endsWith(".md") ? last : `${last}.md`;
  return [...parts.slice(0, -1), fileName].join("/");
}

function extractTitle(fileName: string, content: string): string {
  // Parity with desktop C++ titleFromText (src/vaultmanager.cpp): scan the
  // first 12 lines, each trimmed; the first line starting with "# " wins
  // and its remainder, trimmed, is the title (an empty remainder does not
  // stop the scan). Fallback is unchanged: file name without a trailing
  // ".md" (case-insensitive).
  const lines = content.split("\n");
  const limit = Math.min(12, lines.length);
  for (let i = 0; i < limit; i++) {
    const line = (lines[i] ?? "").trim();
    if (line.startsWith("# ")) {
      const heading = line.slice(2).trim();
      if (heading) return heading;
    }
  }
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
  const collectionTombstonesFile = join(metaDir, "collection-tombstones.json");
  const manifestFile = join(metaDir, "manifest.json");
  const historyDir = join(metaDir, "history");
  const settingsFile = join(metaDir, "settings.json");
  const localAdminTokenFile = join(metaDir, "local-admin.token");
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
  // restrictive umask/explicit modes above: metaDir -> 0700, metaDir
  // top-level files -> 0600, under historyDir every directory -> 0700 and
  // every file -> 0600, collection dirs under vaultDir -> 0700 and *.md
  // files directly in collections -> 0600. Bounded walk (meta files and
  // collections one level; only history recurses, lstat-based with depth
  // and entry caps so a symlink or pathological tree cannot make startup
  // chase the filesystem). Best effort per entry: missing/unreadable/
  // vanished/symlinked entries are skipped and must never prevent startup.
  try {
    if (existsSync(metaDir)) chmodSync(metaDir, 0o700);
  } catch {
    // Best-effort sweep.
  }
  let sweepHistoryVisited = 0;
  const sweepHistoryDir = (dir: string, depth: number): void => {
    let names: string[];
    try {
      names = readdirSync(dir);
    } catch {
      return;
    }
    for (const name of names) {
      if (sweepHistoryVisited >= SWEEP_HISTORY_MAX_ENTRIES) return;
      sweepHistoryVisited++;
      const entryPath = join(dir, name);
      try {
        // lstat, not stat: never follow a symlink out of historyDir (its
        // target gets neither chmod'ed nor recursed into).
        const st = lstatSync(entryPath);
        if (st.isSymbolicLink()) continue;
        if (st.isDirectory()) {
          try {
            chmodSync(entryPath, 0o700);
          } catch {
            // Best-effort per entry.
          }
          if (depth < SWEEP_HISTORY_MAX_DEPTH) sweepHistoryDir(entryPath, depth + 1);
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
      sweepHistoryDir(historyDir, 0);
    }
  } catch {
    // Best-effort sweep.
  }
  try {
    // metaDir top-level files -> 0600 (history subdir handled above;
    // do not recurse into meta subdirectories here).
    try {
      for (const name of readdirSync(metaDir)) {
        const entryPath = join(metaDir, name);
        try {
          if (!statSync(entryPath).isFile()) continue;
          try {
            chmodSync(entryPath, 0o600);
          } catch {
            // Best-effort per entry.
          }
        } catch {
          // Vanished/unreadable entry: skip it.
        }
      }
    } catch {
      // Best-effort sweep.
    }
    // Collection dirs -> 0700 and *.md files directly in them -> 0600.
    // One level only: nested dirs/files under a collection are untouched.
    try {
      for (const entry of readdirSync(vaultDir, { withFileTypes: true })) {
        if (!entry.isDirectory() || entry.name.startsWith(".")) continue;
        const colDir = join(vaultDir, entry.name);
        try {
          chmodSync(colDir, 0o700);
        } catch {
          // Best-effort per entry.
        }
        try {
          for (const fileEntry of readdirSync(colDir, { withFileTypes: true })) {
            if (!fileEntry.isFile()) continue;
            if (!fileEntry.name.toLowerCase().endsWith(".md")) continue;
            try {
              chmodSync(join(colDir, fileEntry.name), 0o600);
            } catch {
              // Best-effort per entry.
            }
          }
        } catch {
          // Best-effort per entry.
        }
      }
    } catch {
      // Best-effort sweep.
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
  let collectionTombstones: Record<string, number> = loadJson<Record<string, number>>(
    collectionTombstonesFile,
    {},
  );
  if (
    !collectionTombstones ||
    typeof collectionTombstones !== "object" ||
    Array.isArray(collectionTombstones)
  ) {
    collectionTombstones = {};
  }
  // Collection dirs known at startup (seeded below) / after the last
  // snapshot reconcile pass, plus API-created ones. The snapshot reconciler
  // diffs this (unioned with manifest collections) against disk so a
  // vanished dir mints a collection tombstone even for empty collections
  // the manifest never tracked.
  let knownCollections = new Set<string>();
  let manifest: Record<string, string> = loadJson<Record<string, string>>(manifestFile, {});
  let settings: SyncSettings = loadJson<SyncSettings>(settingsFile, { shareAiOnPair: false });

  // Per-vault /local admin token (packet R6D6 §6.1): same-UID-only secret
  // in metaDir (0700 dir, 0600 file) that only the vault owner's UID can
  // read, unlike loopback reachability which every local UID has. The
  // daemon is the single writer; the desktop re-reads this file per
  // request (R6B30). Never logged and never returned in any response.
  // Load-or-create runs here — after metaDir creation/sweep and before
  // Bun.serve below — so there is no startup window serving /local/*
  // unauthenticated, and a provisioning failure throws out of
  // createSyncDaemon (fail closed) instead of serving open admin routes.
  function loadOrCreateLocalAdminToken(): string {
    let existing: string | null = null;
    try {
      existing = readFileSync(localAdminTokenFile, "utf8").trim();
    } catch (e) {
      // Read errors other than ENOENT (unreadable token file): throw and
      // abort startup rather than regenerate around a file we could not
      // inspect — fail closed per packet §8.
      if ((e as { code?: string })?.code !== "ENOENT") throw e;
    }
    if (existing && /^[0-9a-f]{64}$/i.test(existing)) {
      try {
        chmodSync(localAdminTokenFile, 0o600);
      } catch {
        // Best-effort: the startup sweep above already repairs meta modes.
      }
      return existing;
    }
    if (existing !== null) {
      // Readable but corrupt (empty/short/not 64-hex): remove it so the
      // wx creation below can replace it with a fresh token. Re-read
      // immediately before unlinking and only unlink if the content is
      // still exactly the corrupt content observed above: a concurrent
      // starter may already have unlinked the corrupt file and wx-created
      // a valid token, and unlinking blindly would delete that valid
      // file while this starter goes on serving its own different token
      // (desktop re-reads the file per request and would then 401
      // against us). If the content changed, skip the unlink — the wx
      // creation below then EEXISTs and adopts the winner's valid token.
      // Residual window: a concurrent starter can still replace the file
      // between the compare and the unlink; that window is the gap
      // between the two syscalls and cannot be closed without a lock.
      // Unreadable re-reads stay fail-closed (throw), as at first read.
      let current: string | null = null;
      try {
        current = readFileSync(localAdminTokenFile, "utf8").trim();
      } catch (e) {
        if ((e as { code?: string })?.code !== "ENOENT") throw e;
        current = null; // already gone (concurrent starter unlinked it)
      }
      if (current !== null && current === existing) {
        unlinkSync(localAdminTokenFile);
      }
    }
    const token = randomBytes(32).toString("hex");
    try {
      // mode at creation so the file is never briefly group/world-readable;
      // wx means a concurrent starter's token is adopted, never clobbered.
      writeFileSync(localAdminTokenFile, token + "\n", { encoding: "utf8", mode: 0o600, flag: "wx" });
    } catch (e) {
      if ((e as { code?: string })?.code === "EEXIST") {
        const winner = readFileSync(localAdminTokenFile, "utf8").trim();
        if (/^[0-9a-f]{64}$/i.test(winner)) {
          try {
            chmodSync(localAdminTokenFile, 0o600);
          } catch {
            // Best-effort, as above.
          }
          return winner;
        }
      }
      throw e;
    }
    return token;
  }
  const localAdminToken = loadOrCreateLocalAdminToken();
  // In-memory page index keyed by relPath; populated lazily by listPages().
  const pageIndex = new Map<string, PageIndexEntry>();
  // GET /api/vault snapshot cache, so unchanged 304 polls skip listPages()'s
  // per-file stat scan. A snapshot is served only while ALL hold: generation
  // unchanged (every API/local page, tombstone or collection mutation bumps
  // it synchronously via persistManifest/persistTombstones/
  // persistCollectionTombstones, and ensureCollectionDir for a brand-new
  // empty collection), age < vaultCacheMaxAgeMs, and the directory stamp
  // (vault + every walkable dir's ino/mtime/ctime/size) is unchanged.
  // Staleness bound: API/local writes 0 (next poll rebuilds); external
  // create/delete/rename at any depth, next poll via the stamp; external
  // in-place content edits (dir stamp unchanged) at most
  // vaultCacheMaxAgeMs from cache build — the reconcile interval when the
  // reconciler is enabled (default 5000ms), since its forced rescan
  // refreshes this cache. Reconciler disabled (0): cache bypassed entirely,
  // full scan per poll exactly as before. serverTimeMs is never cached.
  const vaultCacheMaxAgeMs = reconcileIntervalMs > 0 ? reconcileIntervalMs : 0;
  let vaultCacheGeneration = 0;
  let vaultCache: VaultCacheSnapshot | null = null;

  function bumpVaultCacheGeneration() {
    vaultCacheGeneration++;
  }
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

  // KDE Connect-class foundation: ephemeral event hub, per-device runtime
  // state, and the feature route registry. Feature modules only fill their
  // own files under features/; routes are dispatched after built-in routes.
  const eventHub = new EventHub();
  const deviceState = new DeviceStateStore({ pcBatteryRoot: options.pcBatteryRoot });
  const featureRegistry = new FeatureRegistry(featureModules);
  const capabilities = featureRegistry.capabilities();
  const incomingDir = resolve(
    options.incomingDir || process.env.NOTESMAX_INCOMING_DIR || join(homedir(), "Downloads", "notesmex"),
  );
  for (const d of devices) deviceState.touch(d.id, d.lastSeenMs);
  void featureRegistry.runInit({ events: eventHub, deviceState, metaDir, incomingDir });

  // Per-device token bucket for POST /api/events (20/s, burst 40).
  const EVENT_POST_RATE_PER_SEC = 20;
  const EVENT_POST_BURST = 40;
  const eventPostBuckets = new Map<string, { tokens: number; lastMs: number }>();
  function takeEventPostToken(deviceId: string): boolean {
    const nowMs = Date.now();
    let bucket = eventPostBuckets.get(deviceId);
    if (!bucket) {
      bucket = { tokens: EVENT_POST_BURST, lastMs: nowMs };
      eventPostBuckets.set(deviceId, bucket);
    }
    const elapsedSec = Math.max(0, nowMs - bucket.lastMs) / 1000;
    bucket.tokens = Math.min(EVENT_POST_BURST, bucket.tokens + elapsedSec * EVENT_POST_RATE_PER_SEC);
    bucket.lastMs = nowMs;
    if (bucket.tokens < 1) return false;
    bucket.tokens -= 1;
    return true;
  }

  // Event types a paired phone may publish through POST /api/events.
  const PHONE_EVENT_TYPES = new Set([
    "battery",
    "ping",
    "notification.posted",
    "notification.removed",
    "media.state",
    "share.text",
    "command.result",
  ]);

  function eventsResponseJson(result: {
    events: unknown[];
    cursor: number;
    resync: boolean;
  }): Record<string, unknown> {
    const body: Record<string, unknown> = { events: result.events, cursor: result.cursor };
    if (result.resync) body.resync = true;
    return body;
  }

  function buildFeatureContext(
    req: Request,
    url: URL,
    scope: FeatureScope,
    srv: { port: number },
    device: PairedDevice | undefined,
    clientIp: string | undefined,
  ): FeatureContextInput {
    return {
      req,
      url,
      scope,
      device,
      clientIp,
      events: eventHub,
      deviceState,
      clipboard,
      metaDir,
      incomingDir,
      host: { name: hostname(), port: srv.port, urls: discoverUrls(srv.port, tlsEnabled) },
      json,
      readJson: <T = Record<string, unknown>>(maxBytes?: number) => readJsonBody<T>(req, maxBytes),
      readText: (maxBytes?: number) => readTextBody(req, maxBytes),
      readBytes: (maxBytes?: number) => readBytesBody(req, maxBytes),
      contentLengthExceeds: (maxBytes: number) => featureContentLengthExceeds(req, maxBytes),
    };
  }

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
    // Bump before the write (and regardless of its outcome): in-memory
    // tombstones (already mutated by the caller) are part of the cached
    // vault snapshot + ETag, so the next poll must rebuild.
    bumpVaultCacheGeneration();
    saveJson(tombstonesFile, tombstones, false);
  }

  function persistCollectionTombstones() {
    bumpVaultCacheGeneration();
    saveJson(collectionTombstonesFile, collectionTombstones, false);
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

  // Wire contract: collection is the first path segment only, at any depth.
  function collectionOf(relPath: string): string {
    const idx = relPath.indexOf("/");
    return idx === -1 ? relPath : relPath.slice(0, idx);
  }

  // Ensure absDir (a page's parent dir, any depth, or a top-level
  // collection dir) exists and clear any stale collection tombstone for
  // `collection`: a daemon-created/touched collection dir is live by
  // definition, and with the reconciler disabled nothing else clears the
  // tombstone — a phone honouring it would delete its local collection.
  // Clearing here (every PUT/restore/rename mkdir site) mirrors the
  // reconciler's disk-present-supersedes-tombstone rule. Bumps the vault
  // cache generation when the top-level dir is brand new (the collections
  // list changed even if no page/tombstone persist follows, e.g. POST
  // /api/collection); a cleared tombstone bumps via its persist.
  function ensureCollectionDir(collection: string, absDir: string): void {
    if (!collection) {
      mkdirSync(absDir, { recursive: true });
      return;
    }
    const existed = existsSync(resolveInsideVault(collection));
    mkdirSync(absDir, { recursive: true });
    if (!existed) bumpVaultCacheGeneration();
    knownCollections.add(collection);
    if (collection in collectionTombstones) {
      delete collectionTombstones[collection];
      persistCollectionTombstones();
    }
  }

  function listCollections(): string[] {
    return readdirSync(vaultDir, { withFileTypes: true })
      .filter((d) => d.isDirectory() && !d.name.startsWith("."))
      .map((d) => d.name)
      .sort((a, b) => a.localeCompare(b, undefined, { sensitivity: "base" }));
  }

  // Recursive page-file walk (nested vaults): every *.md file under each
  // top-level collection, at any folder depth the path grammar admits.
  // Hidden entries are skipped at every level, symlinked dirs/files are
  // never followed (Dirent type checks), and descent stops where a file
  // would exceed MAX_SEGMENTS segments, so deeper on-disk files stay
  // invisible exactly as subdir files were before nesting. Vanished dirs
  // are treated as empty; other readdir errors propagate like the old
  // per-collection readdirSync did.
  function scanPageFiles(): Array<{ relPath: string; collection: string; name: string; abs: string }> {
    const found: Array<{ relPath: string; collection: string; name: string; abs: string }> = [];
    const walk = (absDir: string, relDir: string, dirSegments: number): void => {
      let entries: Array<{ name: string; isDirectory(): boolean; isFile(): boolean }>;
      try {
        entries = readdirSync(absDir, { withFileTypes: true });
      } catch (e) {
        if (isVanishedFileError(e)) return;
        throw e;
      }
      for (const entry of entries) {
        if (entry.name.startsWith(".")) continue;
        const abs = join(absDir, entry.name);
        if (entry.isDirectory()) {
          // Files inside would have dirSegments + 2 segments.
          if (dirSegments + 2 <= MAX_SEGMENTS) walk(abs, `${relDir}/${entry.name}`, dirSegments + 1);
          continue;
        }
        if (!entry.isFile() || !entry.name.endsWith(".md")) continue;
        found.push({
          relPath: `${relDir}/${entry.name}`,
          collection: collectionOf(relDir),
          name: entry.name,
          abs,
        });
      }
    };
    for (const collection of listCollections()) {
      walk(join(vaultDir, collection), collection, 1);
    }
    return found;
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
    for (const file of scanPageFiles()) {
      const { relPath, collection, abs } = file;
      const entryName = file.name;
      seen.add(relPath);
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
          name: entryName,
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
      const title = extractTitle(entryName, content);
      pageIndex.set(relPath, {
        mtimeMs: st.mtimeMs,
        sizeBytes: st.size,
        sha256,
        collection,
        name: entryName,
        title,
      });
      pages.push({
        path: relPath,
        collection,
        name: entryName,
        title,
        updatedAtMs: Math.round(st.mtimeMs),
        sha256,
        size: st.size,
      });
    }
    for (const relPath of pageIndex.keys()) {
      if (!seen.has(relPath)) pageIndex.delete(relPath);
    }
    pages.sort((a, b) => b.updatedAtMs - a.updatedAtMs);
    return pages;
  }

  // Cheap stamp for the vault cache: vault dir + every dir the page walker
  // can enter (hidden/symlink entries skipped, same cap), by
  // ino/mtime/ctime/size. Entry create/delete/rename at any depth changes
  // its parent dir's mtime/ctime, so this catches structural changes
  // without stat'ing every page file. In-place content edits do not move
  // it — those are bounded by vaultCacheMaxAgeMs (see cache state comment).
  function computeVaultDirStamp(): string {
    const parts: string[] = [];
    const stampDir = (abs: string, label: string): void => {
      try {
        const st = statSync(abs);
        parts.push(`${label}:${st.ino}:${st.mtimeMs}:${st.ctimeMs}:${st.size}`);
      } catch {
        parts.push(`${label}:missing`);
      }
    };
    stampDir(vaultDir, "vault");
    const walkDirs = (absDir: string, relDir: string, dirSegments: number): void => {
      let entries: Array<{ name: string; isDirectory(): boolean; isFile(): boolean }>;
      try {
        entries = readdirSync(absDir, { withFileTypes: true });
      } catch {
        parts.push(`${relDir}:list-error`);
        return;
      }
      for (const entry of entries) {
        if (!entry.isDirectory() || entry.name.startsWith(".")) continue;
        const relPath = `${relDir}/${entry.name}`;
        stampDir(join(absDir, entry.name), relPath);
        if (dirSegments + 1 <= MAX_SEGMENTS - 1) {
          walkDirs(join(absDir, entry.name), relPath, dirSegments + 1);
        }
      }
    };
    walkDirs(vaultDir, "", 0);
    return parts.join("|");
  }

  function storeVaultCacheSnapshot(
    pages: PageManifest[],
    collections: string[],
    dirStamp: string,
  ): VaultCacheSnapshot {
    const snapshot: VaultCacheSnapshot = {
      pages,
      collections,
      tombstones: { ...tombstones },
      collectionTombstoneNames: Object.keys(collectionTombstones).sort((a, b) =>
        a < b ? -1 : a > b ? 1 : 0,
      ),
      etagHex: vaultEtagHex(pages, tombstones, collections, collectionTombstones),
      generation: vaultCacheGeneration,
      dirStamp,
      builtAtMs: Date.now(),
    };
    vaultCache = snapshot;
    return snapshot;
  }

  function getVaultCacheSnapshot(): VaultCacheSnapshot {
    const dirStamp = vaultCacheMaxAgeMs > 0 ? computeVaultDirStamp() : "";
    const nowMs = Date.now();
    if (
      vaultCacheMaxAgeMs > 0 &&
      vaultCache !== null &&
      vaultCache.generation === vaultCacheGeneration &&
      nowMs - vaultCache.builtAtMs >= 0 &&
      nowMs - vaultCache.builtAtMs < vaultCacheMaxAgeMs &&
      dirStamp === vaultCache.dirStamp
    ) {
      return vaultCache;
    }
    // Stamp/generation captured before the scan (all synchronous, so no
    // in-process writer can interleave); an external structural change
    // during the scan moves the stamp, so the next poll rebuilds instead
    // of trusting this snapshot, and a content change is age-bounded.
    const pages = listPages();
    const collections = listCollections();
    return storeVaultCacheSnapshot(pages, collections, dirStamp);
  }

  function historyDirFor(relPath: string): string {
    return join(historyDir, sha1Hex(relPath));
  }

  function pruneHistory(dir: string) {
    try {
      const names = readdirSync(dir).filter((name) => /^\d+-[0-9a-f]{64}\.md$/.test(name));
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
      // 24h older (for older versions), up to the hard cap. Independently
      // of thinning, versions older than HISTORY_MAX_AGE_MS (by their
      // embedded timestamp) are always dropped below.
      const newestMs = entries[0]?.updatedAtMs ?? 0;
      const nowMs = Date.now();
      const keepNames = new Set<string>();
      let lastKeptMs: number | null = null;
      for (const entry of entries) {
        if (nowMs - entry.updatedAtMs > HISTORY_MAX_AGE_MS) continue;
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

  // The embedded filename timestamp is the daemon store time (Date.now),
  // for every caller (PUT/DELETE/restore/rename outgoing snapshots and the
  // reconciler's post-edit snapshot). Embedding the source file mtime, as
  // before, self-purged the undo copy in pruneHistory's same-call max-age
  // sweep when snapshotting a page untouched for >30d. Consequences, all
  // uniform because prune/list already treat the embed as version time:
  // daemon versions sort/age by when the daemon stored them (reconciler
  // post-edit snapshots sort as newest observed, still correct); desktop
  // snapshots sharing this dir embed source mtime (vaultmanager.cpp), so
  // mixed embeds coexist and the same bytes can appear under two embeds.
  function storeVersion(relPath: string, content: string) {
    try {
      const dir = historyDirFor(relPath);
      mkdirSync(dir, { recursive: true });
      const dest = join(dir, `${Date.now()}-${sha256Hex(content)}.md`);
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
      storeVersion(relPath, readFileSync(abs, "utf8"));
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
    // Bump even if the write below fails (swallowed): the page change that
    // prompted this persist already happened on disk / in memory.
    bumpVaultCacheGeneration();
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

  // Carry history to the new path: rename the per-page history dir, or
  // merge it into the target's when both exist. History filenames are
  // timestamp+sha256, so a colliding filename is identical content and is
  // left in place to be removed with the source dir. Best-effort.
  function carryPageHistory(fromRel: string, toRel: string) {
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
  }

  // Shared rename core for /api/page/rename (after its CAS checks) and
  // /local/page/rename (no CAS; desktop already moved the file or not, see
  // the /local adopt branch): version-store outgoing bytes, move the file,
  // carry history, then manifest/tombstone bookkeeping. Callers handle
  // validation, existence/conflict checks and response shaping.
  function performPageRename(args: {
    fromRel: string;
    toRel: string;
    fromAbs: string;
    toAbs: string;
    targetExists: boolean;
    sourceSha256: string;
  }) {
    const { fromRel, toRel, fromAbs, toAbs, targetExists, sourceSha256 } = args;
    // Version-store outgoing bytes first so the rename (and a forced
    // overwrite of the target) is undoable, mirroring PUT/DELETE.
    storeCurrentVersion(fromRel);
    if (targetExists) storeCurrentVersion(toRel);

    ensureCollectionDir(collectionOf(toRel), dirname(toAbs));
    // Rename creates no tmp file (it moves the source in place,
    // keeping its mode); tighten the target to match PUT/restore.
    renameSync(fromAbs, toAbs);
    try {
      chmodSync(toAbs, 0o600);
    } catch {
      // Best-effort permissions.
    }

    carryPageHistory(fromRel, toRel);

    pageIndex.delete(fromRel);
    pageIndex.delete(toRel);
    delete manifest[fromRel];
    manifest[toRel] = sourceSha256;
    persistManifest();

    const renamedAtMs = Date.now();
    tombstones[fromRel] = renamedAtMs;
    if (toRel in tombstones) delete tombstones[toRel];
    persistTombstones();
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
      // Forced full scan (bypasses the vault cache on purpose — this pass
      // is what detects external edits); its result refreshes the cache
      // at the end of a successful pass, stamped from before the scan.
      const dirStampBeforeScan = vaultCacheMaxAgeMs > 0 ? computeVaultDirStamp() : "";
      const scannedPages = listPages();
      for (const page of scannedPages) {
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

      // Collection tombstones (snapshot pass only, mirroring page
      // tombstones above): a collection dir present on disk supersedes its
      // tombstone; a previously known collection (tracked knownCollections
      // unioned with collections from the previous manifest, so empty
      // collections are covered too) whose dir vanished from disk with no
      // tombstone mints one, to propagate the delete to phones.
      let collectionTombstonesChanged = false;
      if (snapshotChangedFiles) {
        const diskCollections = new Set(listCollections());
        for (const name of diskCollections) {
          if (name in collectionTombstones) {
            delete collectionTombstones[name];
            collectionTombstonesChanged = true;
          }
        }
        const previouslyKnownCollections = new Set<string>(knownCollections);
        for (const relPath of Object.keys(previous)) {
          const collection = relPath.split("/")[0];
          if (collection) previouslyKnownCollections.add(collection);
        }
        for (const name of previouslyKnownCollections) {
          if (!diskCollections.has(name) && !(name in collectionTombstones)) {
            collectionTombstones[name] = now;
            collectionTombstonesChanged = true;
          }
        }
        knownCollections = diskCollections;
        // Collection-tombstone GC, mirroring page tombstones below (same
        // retention): without it this map grows forever. Tradeoff: a
        // phone offline past retention can re-POST the collection on its
        // next sync and recreate the (empty) dir; while the pages' own
        // tombstones survive, Android still hard-deletes/conflict-gates
        // the stale local pages, but if both expired together (a forced
        // collection delete mints both at the same instant) stale local
        // copies can resurrect — the same accepted risk as page GC.
        const collectionTombstoneCutoffMs = now - TOMBSTONE_RETENTION_MS;
        for (const [name, deletedAtMs] of Object.entries(collectionTombstones)) {
          if (deletedAtMs < collectionTombstoneCutoffMs) {
            delete collectionTombstones[name];
            collectionTombstonesChanged = true;
          }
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
      if (collectionTombstonesChanged) persistCollectionTombstones();
      // Refresh the vault cache from this pass's scan + post-pass
      // tombstones, so external edits surface within one reconcile
      // interval instead of waiting for cache age expiry.
      if (vaultCacheMaxAgeMs > 0) {
        storeVaultCacheSnapshot(scannedPages, listCollections(), dirStampBeforeScan);
      }
    } catch (e) {
      // A failed pass may have partially mutated in-memory tombstones;
      // invalidate any cached snapshot rather than risk serving it torn.
      bumpVaultCacheGeneration();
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
        deviceState.remove(expiredId);
        eventPostBuckets.delete(expiredId);
        persistDevices(true);
        return null;
      }
      dev.lastSeenMs = nowMs;
      deviceState.touch(dev.id, nowMs);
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
  knownCollections = new Set(listCollections());
  reconcileManifestWithDisk(reconcileIntervalMs > 0);

  const server = Bun.serve({
    hostname: options.host || process.env.NOTESMAX_SYNC_HOST || process.env.OMAWRITE_SYNC_HOST || "0.0.0.0",
    port: options.port ?? Number(process.env.NOTESMAX_SYNC_PORT || process.env.OMAWRITE_SYNC_PORT || DEFAULT_PORT),
    ...(tlsEnabled ? { tls: { cert: tlsConfig.cert!, key: tlsConfig.key! } } : {}),
    maxRequestBodySize: GLOBAL_MAX_REQUEST_BODY_BYTES,
    // Long-polls (/local/events, /api/events) wait up to 25-30 s; Bun's
    // default 10 s idle timeout would cut every poll short.
    idleTimeout: 60,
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
        // Admin-token gate, after the 403 guard family above and before
        // all /local routing: loopback alone is not authorization, any
        // local UID can connect. 401 (not 403) distinguishes "loopback
        // but not authorized" from the browser/proxy attack shapes.
        const providedLocalToken = (req.headers.get("x-notesmax-admin-token") || "").trim();
        if (!localAdminToken || !timingSafeStringEqual(providedLocalToken, localAdminToken)) {
          return json({ error: "Unauthorized" }, 401);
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
            capabilities,
            failedPairAttempts: pendingPair ? pendingPair.totalFailures : 0,
            pairedDevices: devices.map((d) => ({
              id: d.id,
              name: d.name,
              createdAtMs: d.createdAtMs,
              lastSeenMs: d.lastSeenMs,
            })),
          });
        }

        if (req.method === "POST" && pathname === "/local/pair-qr") {
          // Stability: while a pending pair is unexpired, return its
          // existing payload instead of replacing it, so a second QR
          // generation does not kill the first phone's pairing.
          if (pendingPair && pendingPair.expiresAtMs > Date.now()) {
            const payload = pendingPair.payload;
            return json({
              payload,
              shortCode: pendingPair.shortCode,
              urls: discoverUrls(srv.port, tlsEnabled),
              expiresAtMs: pendingPair.expiresAtMs,
              qrPngBase64: generateQrPngBase64(payload),
            });
          }
          const token = randomBytes(24).toString("hex");
          const shortCode = generateShortCode();
          const expiresAtMs = Date.now() + PAIR_TTL_MS;
          const urls = discoverUrls(srv.port, tlsEnabled);
          const payloadObj = {
            v: 1,
            urls,
            pairToken: token,
            name: hostname(),
          };
          const payload = JSON.stringify(payloadObj);
          pendingPair = { token, shortCode, expiresAtMs, totalFailures: 0, payload };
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
          deviceState.clear();
          eventPostBuckets.clear();
          persistDevices(true);
          return json({ ok: true, removed });
        }

        if (req.method === "DELETE" && pathname.startsWith("/local/devices/")) {
          const id = decodeURIComponent(pathname.slice("/local/devices/".length));
          const before = devices.length;
          devices = devices.filter((d) => d.id !== id);
          if (devices.length !== before) {
            deviceState.remove(id);
            eventPostBuckets.delete(id);
            persistDevices(true);
          }
          return json({ ok: true, removed: devices.length !== before });
        }

        // Desktop rename notification (packet A1): desktop has usually
        // already moved the file on the shared vault disk before calling,
        // so this is adopt-first. No device token / CAS here: the /local
        // guard above is the trust boundary. Phone-facing
        // /api/page/rename keeps its exact semantics (missing source 404).
        if (req.method === "POST" && pathname === "/local/page/rename") {
          if (contentLengthExceeds(req, SMALL_JSON_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
          const body = (await req.json().catch(() => null)) as
            | { from?: string; to?: string; force?: boolean }
            | null;
          const fromRel = normalizePagePath(typeof body?.from === "string" ? body.from : "");
          const toRel = normalizePagePath(typeof body?.to === "string" ? body.to : "");
          if (!fromRel || !toRel) return json({ error: "Invalid page path" }, 400);
          if (fromRel === toRel) {
            return json({ error: "Source and target are the same" }, 400);
          }
          const fromAbs = resolveInsideVault(fromRel);
          const toAbs = resolveInsideVault(toRel);
          const fromExists = existsSync(fromAbs);
          const toExists = existsSync(toAbs);
          if (!fromExists && !toExists) return json({ error: "Page not found" }, 404);
          if (!fromExists && toExists) {
            // Adopt: desktop already moved the file (and usually carried
            // history); update manifest/tombstones to match disk now
            // instead of waiting for the reconciler.
            const content = readFileSync(toAbs, "utf8");
            const sha256 = sha256Hex(content);
            const st = statSync(toAbs);
            ensureCollectionDir(collectionOf(toRel), dirname(toAbs));
            manifest[toRel] = sha256;
            delete manifest[fromRel];
            const adoptedAtMs = Date.now();
            tombstones[fromRel] = adoptedAtMs;
            delete tombstones[toRel];
            persistManifest();
            persistTombstones();
            pageIndex.delete(fromRel);
            pageIndex.delete(toRel);
            // Best-effort merge of any stray from-history (desktop
            // usually already carried it to the target dir).
            carryPageHistory(fromRel, toRel);
            return json({
              ok: true,
              adopted: true,
              path: toRel,
              sha256,
              updatedAtMs: Math.round(st.mtimeMs),
              conflict: false,
            });
          }
          // From exists: full rename via the shared core (no CAS here).
          // Both exist without force mirrors /api target-conflict 409.
          if (toExists && !body?.force) {
            const targetContent = readFileSync(toAbs, "utf8");
            const targetSha256 = sha256Hex(targetContent);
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
          const sourceContent = readFileSync(fromAbs, "utf8");
          const sourceSha256 = sha256Hex(sourceContent);
          performPageRename({
            fromRel,
            toRel,
            fromAbs,
            toAbs,
            targetExists: toExists,
            sourceSha256,
          });
          const st = statSync(toAbs);
          return json({
            ok: true,
            adopted: false,
            path: toRel,
            sha256: sourceSha256,
            updatedAtMs: Math.round(st.mtimeMs),
            conflict: false,
          });
        }

        if (req.method === "POST" && pathname === "/local/page/delete") {
          if (contentLengthExceeds(req, SMALL_JSON_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
          const body = (await req.json().catch(() => null)) as { path?: string } | null;
          const rel = normalizePagePath(typeof body?.path === "string" ? body.path : "");
          if (!rel) return json({ error: "Invalid page path" }, 400);
          const abs = resolveInsideVault(rel);
          if (existsSync(abs)) {
            // Mirror /api DELETE success path (version-store, then unlink).
            storeCurrentVersion(rel);
            unlinkSync(abs);
            forgetPage(rel);
            const deletedAtMs = Date.now();
            tombstones[rel] = deletedAtMs;
            persistTombstones();
            return json({ ok: true, path: rel, deletedAtMs });
          }
          // Already gone on disk (desktop deleted it): ensure the
          // tombstone + manifest cleanup so phones do not resurrect it.
          forgetPage(rel);
          const deletedAtMs = Date.now();
          tombstones[rel] = deletedAtMs;
          persistTombstones();
          return json({ ok: true, adopted: true, path: rel, deletedAtMs });
        }

        // ---- KDE Connect-class foundation: local device/event routes ----

        if (req.method === "GET" && pathname === "/local/events") {
          const poll = parseEventPollQuery(url);
          if (!poll.ok) return json({ error: poll.error }, 400);
          const result = await eventHub.wait(poll.since, DESKTOP_IDENTITY, poll.timeoutMs);
          if (result.conflict) return json({ error: "Too many concurrent event polls" }, 409);
          if (result.closed) return json({ error: "Server stopping" }, 503);
          return json(eventsResponseJson(result));
        }

        if (req.method === "GET" && pathname === "/local/devices") {
          const pc = deviceState.pcState();
          return json({
            devices: devices.map((d) => {
              const runtime = deviceState.get(d.id);
              return {
                id: d.id,
                name: d.name,
                online: deviceState.isOnline(d.id),
                lastSeenMs: Math.max(d.lastSeenMs, runtime?.lastSeenMs ?? 0),
                battery: runtime?.battery ?? null,
                media: runtime?.media ?? null,
                notificationCount: runtime?.notificationCount ?? 0,
              };
            }),
            capabilities,
            desktop: { name: hostname(), online: true, battery: pc.battery, media: pc.media },
          });
        }

        if (req.method === "POST" && pathname === "/local/ping") {
          if (contentLengthExceeds(req, SMALL_JSON_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
          const body = (await req.json().catch(() => null)) as
            | { deviceId?: unknown; message?: unknown }
            | null;
          const deviceId = typeof body?.deviceId === "string" ? body.deviceId : "";
          const target = devices.find((d) => d.id === deviceId);
          if (!target) return json({ error: "Unknown device" }, 404);
          const message = typeof body?.message === "string" ? body.message.slice(0, 256) : undefined;
          const event = eventHub.publish(
            DESKTOP_IDENTITY,
            "ping",
            message === undefined ? {} : { message },
            target.id,
          );
          return json({ ok: true, seq: event.seq });
        }

        if (req.method === "POST" && pathname === "/local/clipboard") {
          if (contentLengthExceeds(req, CLIPBOARD_MAX_BODY_BYTES)) {
            return json({ error: "Request body too large" }, 413);
          }
          const body = (await req.json().catch(() => null)) as
            | { kind?: "text" | "image"; mime?: string; text?: string; dataBase64?: string }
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
              sourceDevice: hostname(),
            });
            for (const d of devices) {
              eventHub.publish(
                DESKTOP_IDENTITY,
                "clipboard.changed",
                { sha256: saved.sha256, kind: saved.kind },
                d.id,
              );
            }
            return json({ ok: true, sha256: saved.sha256, updatedAtMs: saved.updatedAtMs });
          } catch (e) {
            return json({ error: (e as Error).message || "Clipboard update failed" }, 400);
          }
        }

        const localFeatureResponse = await featureRegistry.handle(
          req.method,
          pathname,
          "local",
          buildFeatureContext(req, url, "local", srv, undefined, clientIp),
        );
        if (localFeatureResponse) return localFeatureResponse;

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

        // Consume-before-mint: persist shareAiOnPair=false BEFORE minting
        // or persisting the new device, so a crash/failure between mint
        // and consumption cannot leave the one-shot AI key armed for a
        // second pairing. If that persist fails, fail the pair request
        // rather than minting (the flag stays armed in memory and on
        // disk, so a retry with a fresh QR can still consume it once).
        const shouldShareAiOnPair = settings.shareAiOnPair;
        if (shouldShareAiOnPair) {
          settings.shareAiOnPair = false;
          try {
            persistSettings();
          } catch (e) {
            settings.shareAiOnPair = true;
            console.error(
              `[notesmax-sync] failed to persist shareAiOnPair consumption before minting device: ${e instanceof Error ? e.message : String(e)}`,
            );
            return json({ error: "Failed to persist pairing settings" }, 503);
          }
        }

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
        // desktop opt-in. The flag was already consumed and persisted
        // before minting above; consuming again in finally is
        // belt-and-braces so the null (no/unusable AI config on disk)
        // and throw (unreadable conf) paths cannot leave it armed for a
        // later pairing; a read failure just pairs without AI config
        // instead of failing a pairing whose device token was already
        // minted and persisted.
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
          capabilities,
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

        // ---- KDE Connect-class foundation: device event stream + snapshot ----

        if (req.method === "GET" && pathname === "/api/events") {
          const poll = parseEventPollQuery(url);
          if (!poll.ok) return json({ error: poll.error }, 400);
          deviceState.touch(dev.id);
          deviceState.openPoll(dev.id);
          try {
            const result = await eventHub.wait(poll.since, dev.id, poll.timeoutMs);
            if (result.conflict) return json({ error: "Too many concurrent event polls" }, 409);
            if (result.closed) return json({ error: "Server stopping" }, 503);
            return json(eventsResponseJson(result));
          } finally {
            deviceState.closePoll(dev.id);
          }
        }

        if (req.method === "POST" && pathname === "/api/events") {
          if (!takeEventPostToken(dev.id)) {
            return json({ error: "Too many events" }, 429);
          }
          let body: { type?: unknown; data?: unknown } | null;
          try {
            body = await readJsonBody<{ type?: unknown; data?: unknown }>(
              req,
              SMALL_JSON_MAX_BODY_BYTES,
            );
          } catch (e) {
            const status = (e as { status?: number }).status ?? 400;
            return json({ error: (e as Error).message || "Invalid event payload" }, status === 413 ? 413 : 400);
          }
          const type = body && typeof body.type === "string" ? body.type : "";
          if (!PHONE_EVENT_TYPES.has(type)) {
            return json({ error: "Unsupported event type" }, 400);
          }
          const rawData = body?.data === undefined ? {} : body?.data;
          if (!rawData || typeof rawData !== "object" || Array.isArray(rawData)) {
            return json({ error: "Invalid event data" }, 400);
          }
          let data: Record<string, unknown> = rawData as Record<string, unknown>;
          if (type === "battery") {
            const battery = normalizeBatteryState(rawData);
            if (!battery) return json({ error: "Invalid battery payload" }, 400);
            deviceState.setBattery(dev.id, battery);
            data = battery;
          } else if (type === "media.state") {
            const media = normalizeMediaState(rawData);
            if (!media) return json({ error: "Invalid media payload" }, 400);
            deviceState.setMedia(dev.id, media);
            data = media as Record<string, unknown>;
          } else if (type === "notification.posted") {
            deviceState.adjustNotificationCount(dev.id, 1);
          } else if (type === "notification.removed") {
            deviceState.adjustNotificationCount(dev.id, -1);
          } else if (type === "ping" && typeof data.message === "string") {
            data = { ...data, message: data.message.slice(0, 256) };
          }
          // `from` is always the authenticated device; a body-supplied from is ignored.
          const event = eventHub.publish(dev.id, type, data, DESKTOP_IDENTITY);
          return json({ seq: event.seq });
        }

        if (req.method === "GET" && pathname === "/api/devices") {
          const pc = deviceState.pcState();
          return json({
            host: { name: hostname(), deviceId: DESKTOP_IDENTITY },
            capabilities,
            battery: pc.battery,
            media: pc.media,
            desktop: { name: hostname(), online: true },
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
          const snapshot = getVaultCacheSnapshot();
          const { pages, collections, etagHex } = snapshot;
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
              tombstones: snapshot.tombstones,
              collectionTombstones: snapshot.collectionTombstoneNames,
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
          const collection = collectionOf(rel);
          const name = rel.slice(rel.lastIndexOf("/") + 1);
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

          performPageRename({ fromRel, toRel, fromAbs, toAbs, targetExists, sourceSha256 });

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
          ensureCollectionDir(collectionOf(rel), dirname(abs));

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

          ensureCollectionDir(collectionOf(rel), dirname(abs));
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
          ensureCollectionDir(name, resolveInsideVault(name));
          return json({ ok: true, name });
        }

        if (req.method === "DELETE" && pathname === "/api/collection") {
          const name = sanitizeCollectionName(url.searchParams.get("name") || "");
          if (!name) return json({ error: "Invalid collection name" }, 400);
          const abs = resolveInsideVault(name);
          if (!existsSync(abs)) {
            // Already gone (e.g. removed externally): still record the
            // delete intent so phones drop their copy of the collection.
            collectionTombstones[name] = Date.now();
            knownCollections.delete(name);
            persistCollectionTombstones();
            return json({ ok: true, name });
          }
          const entries = readdirSync(abs);
          if (entries.length > 0 && url.searchParams.get("force") !== "1") {
            return json({ error: "Collection is not empty" }, 409);
          }
          const now = Date.now();
          // Tombstone every page in the subtree (any depth) before the
          // recursive delete below, reusing the listPages walker so the
          // hidden/symlink/depth policy matches exactly; pages deeper
          // than the grammar cap were never listed, so need no tombstone.
          for (const file of scanPageFiles()) {
            if (file.collection !== name) continue;
            // Version-store each page before the recursive delete below.
            storeCurrentVersion(file.relPath);
            tombstones[file.relPath] = now;
            delete manifest[file.relPath];
            pageIndex.delete(file.relPath);
          }
          rmSync(abs, { recursive: true, force: true });
          collectionTombstones[name] = now;
          knownCollections.delete(name);
          persistManifest();
          persistTombstones();
          persistCollectionTombstones();
          return json({ ok: true, name });
        }

        const apiFeatureResponse = await featureRegistry.handle(
          req.method,
          pathname,
          "api",
          buildFeatureContext(req, url, "api", srv, dev, clientIp),
        );
        if (apiFeatureResponse) return apiFeatureResponse;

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
      eventHub.closeAll();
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
