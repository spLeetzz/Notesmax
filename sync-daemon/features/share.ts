import type { FeatureContext, FeatureModule } from "./registry";
import { FeatureHttpError } from "./registry";
import { DESKTOP_IDENTITY } from "../events";

export const SHARE_TEXT_MAX_BYTES = 8 * 1024;
/** JSON envelope cap: 8 KiB of text can expand when escaped. */
export const SHARE_JSON_MAX_BYTES = 32 * 1024;

export type ShareKind = "text" | "url";

export interface NormalizedShare {
  kind: ShareKind;
  text: string;
  bytes: number;
}

const DEVICE_ID_PATTERN = /^[A-Za-z0-9._:-]{1,128}$/;
const ALLOWED_KEYS = new Set(["deviceId", "kind", "text"]);
const textEncoder = new TextEncoder();

/**
 * Validate and normalize a `share.text` payload (`{kind, text}`).
 * Throws FeatureHttpError(400) for a bad shape/kind/URL and (413) when the
 * UTF-8 text exceeds the 8 KiB cap. URL shares are restricted to http/https
 * so the receiving device never opens an arbitrary scheme.
 */
export function normalizeShare(input: unknown): NormalizedShare {
  if (!input || typeof input !== "object" || Array.isArray(input)) {
    throw new FeatureHttpError(400, "Invalid share payload");
  }
  const src = input as Record<string, unknown>;
  const kind = src.kind;
  if (kind !== "text" && kind !== "url") {
    throw new FeatureHttpError(400, "Invalid share kind");
  }
  if (typeof src.text !== "string") {
    throw new FeatureHttpError(400, "Missing share text");
  }
  const text = src.text.trim();
  if (!text) throw new FeatureHttpError(400, "Share text is empty");
  const bytes = textEncoder.encode(text).byteLength;
  if (bytes > SHARE_TEXT_MAX_BYTES) {
    throw new FeatureHttpError(413, "Share text too large");
  }
  if (kind === "url") {
    let parsed: URL;
    try {
      parsed = new URL(text);
    } catch {
      throw new FeatureHttpError(400, "Invalid URL");
    }
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
      throw new FeatureHttpError(400, "URL must use http or https");
    }
  }
  return { kind, text, bytes };
}

async function shareToDevice(ctx: FeatureContext): Promise<Response> {
  const body = await ctx.readJson<Record<string, unknown>>(SHARE_JSON_MAX_BYTES);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    throw new FeatureHttpError(400, "Invalid share payload");
  }
  for (const key of Object.keys(body)) {
    if (!ALLOWED_KEYS.has(key)) throw new FeatureHttpError(400, `Unknown field: ${key}`);
  }
  const deviceId = typeof body.deviceId === "string" ? body.deviceId.trim() : "";
  if (!deviceId || !DEVICE_ID_PATTERN.test(deviceId)) {
    throw new FeatureHttpError(400, "Invalid deviceId");
  }
  const share = normalizeShare(body);
  const event = ctx.events.publish(
    DESKTOP_IDENTITY,
    "share.text",
    { kind: share.kind, text: share.text },
    deviceId,
  );
  return ctx.json({ ok: true, seq: event.seq, deviceId, kind: share.kind, bytes: share.bytes });
}

// Share text/URL (B6). Phone -> desktop share.text flows through POST /api/events
// (whitelisted by the foundation); this module adds the desktop -> phone route.
export const shareModule: FeatureModule = {
  id: "share",
  capabilities: ["share"],
  routes: [
    {
      method: "POST",
      path: "/local/share",
      scope: "local",
      handler: shareToDevice,
    },
  ],
};
