/**
 * Feature module registry for the notesmex sync daemon.
 *
 * Feature builders own one file under sync-daemon/features/ and register
 * routes there; server.ts only iterates this registry after all built-in
 * routes have been tried, so existing routes always win. A feature route
 * is one of:
 *   - scope "api":   `/api/...`, runs only after bearer device auth.
 *   - scope "local": `/local/...`, runs only after the loopback + admin
 *                    token gate.
 * Paths may include `:name` segments (e.g. `/api/files/:id`); captured
 * values arrive URL-decoded in `ctx.params`.
 */

import type { ClipboardBridge } from "../clipboard";
import type { DeviceStateStore } from "../device-state";
import type { EventHub } from "../events";
import type { PairedDevice } from "../server";

export type FeatureScope = "api" | "local";

export interface FeatureHostInfo {
  name: string;
  port: number;
  urls: string[];
}

export interface FeatureContext {
  req: Request;
  url: URL;
  scope: FeatureScope;
  /** Authenticated phone for scope "api"; undefined for scope "local". */
  device?: PairedDevice;
  /** URL-decoded `:name` captures from the matched route path. */
  params: Record<string, string>;
  clientIp?: string;
  events: EventHub;
  deviceState: DeviceStateStore;
  clipboard: ClipboardBridge;
  metaDir: string;
  incomingDir: string;
  host: FeatureHostInfo;
  json(data: unknown, status?: number): Response;
  /** Read and parse a JSON body, enforcing `maxBytes` (default 64 KiB). */
  readJson<T = Record<string, unknown>>(maxBytes?: number): Promise<T>;
  readText(maxBytes?: number): Promise<string>;
  readBytes(maxBytes?: number): Promise<Uint8Array>;
  /** True when a declared Content-Length already exceeds `maxBytes`. */
  contentLengthExceeds(maxBytes: number): boolean;
}

export type FeatureContextInput = Omit<FeatureContext, "params">;

export type FeatureHandler = (ctx: FeatureContext) => Promise<Response> | Response;

export interface FeatureRoute {
  method: string;
  path: string;
  scope: FeatureScope;
  handler: FeatureHandler;
}

export interface FeatureInitContext {
  events: EventHub;
  deviceState: DeviceStateStore;
  metaDir: string;
  incomingDir: string;
}

export interface FeatureModule {
  id: string;
  /** Capability names advertised via /local/status and the pair response. */
  capabilities?: readonly string[];
  routes: FeatureRoute[];
  /** Optional one-time setup (e.g. subscribe to the event hub). */
  init?(ctx: FeatureInitContext): void | Promise<void>;
}

export const DEFAULT_FEATURE_JSON_MAX_BYTES = 64 * 1024;

/** Throw from a feature handler to return `{ error: message }` with `status`. */
export class FeatureHttpError extends Error {
  constructor(public readonly status: number, message: string) {
    super(message);
    this.name = "FeatureHttpError";
  }
}

function declaredContentLength(req: Request): number | null {
  const raw = req.headers.get("content-length");
  if (!raw) return null;
  const n = Number(raw);
  return Number.isFinite(n) && n >= 0 ? n : null;
}

export function contentLengthExceeds(req: Request, maxBytes: number): boolean {
  const declared = declaredContentLength(req);
  return declared !== null && declared > maxBytes;
}

export async function readBytesBody(
  req: Request,
  maxBytes: number = DEFAULT_FEATURE_JSON_MAX_BYTES,
): Promise<Uint8Array> {
  if (contentLengthExceeds(req, maxBytes)) {
    throw new FeatureHttpError(413, "Request body too large");
  }
  const bytes = new Uint8Array(await req.arrayBuffer());
  if (bytes.byteLength > maxBytes) {
    throw new FeatureHttpError(413, "Request body too large");
  }
  return bytes;
}

export async function readTextBody(
  req: Request,
  maxBytes: number = DEFAULT_FEATURE_JSON_MAX_BYTES,
): Promise<string> {
  return new TextDecoder().decode(await readBytesBody(req, maxBytes));
}

export async function readJsonBody<T = Record<string, unknown>>(
  req: Request,
  maxBytes: number = DEFAULT_FEATURE_JSON_MAX_BYTES,
): Promise<T> {
  const text = await readTextBody(req, maxBytes);
  if (!text.trim()) throw new FeatureHttpError(400, "Invalid JSON body");
  try {
    return JSON.parse(text) as T;
  } catch {
    throw new FeatureHttpError(400, "Invalid JSON body");
  }
}

interface CompiledRoute {
  route: FeatureRoute;
  segments: string[];
  method: string;
  scope: FeatureScope;
}

function splitPath(path: string): string[] {
  const trimmed = path.replace(/^\/+|\/+$/g, "");
  return trimmed === "" ? [] : trimmed.split("/");
}

function matchSegments(pattern: string[], actual: string[]): Record<string, string> | null {
  if (pattern.length !== actual.length) return null;
  const params: Record<string, string> = {};
  for (let i = 0; i < pattern.length; i++) {
    const seg = pattern[i];
    if (seg.startsWith(":") && seg.length > 1) {
      if (actual[i] === "") return null;
      try {
        params[seg.slice(1)] = decodeURIComponent(actual[i]);
      } catch {
        return null;
      }
      continue;
    }
    if (seg !== actual[i]) return null;
  }
  return params;
}

export interface FeatureMatch {
  route: FeatureRoute;
  params: Record<string, string>;
}

export class FeatureRegistry {
  readonly modules: readonly FeatureModule[];
  private readonly compiled: CompiledRoute[] = [];

  constructor(modules: readonly FeatureModule[]) {
    this.modules = modules;
    for (const module of modules) {
      for (const route of module.routes) {
        this.compiled.push({
          route,
          segments: splitPath(route.path),
          method: route.method.toUpperCase(),
          scope: route.scope,
        });
      }
    }
  }

  /** Union of every registered module's declared capabilities, in order. */
  capabilities(): string[] {
    const out: string[] = [];
    for (const module of this.modules) {
      for (const capability of module.capabilities ?? []) {
        if (!out.includes(capability)) out.push(capability);
      }
    }
    return out;
  }

  match(method: string, pathname: string, scope: FeatureScope): FeatureMatch | null {
    const upper = method.toUpperCase();
    const actual = splitPath(pathname);
    for (const entry of this.compiled) {
      if (entry.scope !== scope || entry.method !== upper) continue;
      const params = matchSegments(entry.segments, actual);
      if (params) return { route: entry.route, params };
    }
    return null;
  }

  /** Run each module's optional init once; a failing init is logged, not fatal. */
  async runInit(init: FeatureInitContext): Promise<void> {
    for (const module of this.modules) {
      if (!module.init) continue;
      try {
        await module.init(init);
      } catch (e) {
        console.error(
          `[notesmax-sync] feature ${module.id} init failed: ${e instanceof Error ? e.message : String(e)}`,
        );
      }
    }
  }

  /**
   * Dispatch a request to a matching feature route, or return null when no
   * route matches. Handler errors become JSON error responses.
   */
  async handle(
    method: string,
    pathname: string,
    scope: FeatureScope,
    input: FeatureContextInput,
  ): Promise<Response | null> {
    const found = this.match(method, pathname, scope);
    if (!found) return null;
    const ctx: FeatureContext = { ...input, params: found.params };
    try {
      return await found.route.handler(ctx);
    } catch (e) {
      if (e instanceof FeatureHttpError) return input.json({ error: e.message }, e.status);
      console.error(
        `[notesmax-sync] feature route ${found.route.method} ${found.route.path} failed: ${e instanceof Error ? e.message : String(e)}`,
      );
      return input.json({ error: "Internal error" }, 500);
    }
  }
}
