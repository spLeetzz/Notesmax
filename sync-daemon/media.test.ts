import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  MAX_MEDIA_POSITION_MS,
  parseMediaCommand,
  parsePlayerctlMetadata,
  playerctlCommandArgv,
  PLAYERCTL_METADATA_FORMAT,
} from "./features/media";
import { createSyncDaemon } from "./server";

const FAKE_PLAYERCTL = `#!/bin/sh
if [ -n "$FAKE_PLAYERCTL_LOG" ]; then
  line=""
  sep=""
  for a in "$@"; do
    line="$line$sep$a"
    sep="|"
  done
  printf '%s\\n' "$line" >> "$FAKE_PLAYERCTL_LOG"
fi
if [ "$1" = "metadata" ]; then
  if [ -n "$FAKE_PLAYERCTL_STATE" ] && [ -f "$FAKE_PLAYERCTL_STATE" ]; then
    cat "$FAKE_PLAYERCTL_STATE"
    exit 0
  fi
  printf 'Stopped\\t\\t\\t\\t0\\n'
  exit 0
fi
if [ -n "$FAKE_PLAYERCTL_EXIT" ]; then
  printf 'fake playerctl failure\\n' >&2
  exit "$FAKE_PLAYERCTL_EXIT"
fi
exit 0
`;

let workDir = "";
let daemon: ReturnType<typeof createSyncDaemon> | null = null;
let baseUrl = "";
let localAuth: Record<string, string> = {};
let fakeBinDir = "";
let stateFile = "";
let logFile = "";
let originalPath = "";
let emptyBinDir = "";

function setupDaemon() {
  const vaultDir = join(workDir, "vault");
  daemon = createSyncDaemon({
    vaultDir,
    port: 0,
    host: "127.0.0.1",
    notesmaxConfPath: join(workDir, "notesmax.conf"),
    enableSystemClipboard: false,
    pcBatteryRoot: join(workDir, "power_supply"),
  });
  baseUrl = `http://127.0.0.1:${daemon.server.port}`;
  const token = readFileSync(join(vaultDir, ".notesmax-sync", "local-admin.token"), "utf8").trim();
  localAuth = { "x-notesmax-admin-token": token };
}

function setPcMetadata(line: string) {
  writeFileSync(stateFile, line, "utf8");
}

function rawLog(): string[] {
  try {
    return readFileSync(logFile, "utf8")
      .split("\n")
      .map((l) => l.trim())
      .filter((l) => l !== "");
  } catch {
    return [];
  }
}

function commandLog(): string[] {
  return rawLog().filter((l) => !l.startsWith("metadata|"));
}

function clearLog() {
  writeFileSync(logFile, "", "utf8");
}

async function waitFor(check: () => boolean, timeoutMs = 1500): Promise<void> {
  const started = Date.now();
  while (Date.now() - started < timeoutMs) {
    if (check()) return;
    await Bun.sleep(15);
  }
  throw new Error("Timed out waiting for condition");
}

beforeEach(() => {
  workDir = mkdtempSync(join(tmpdir(), "notesmax-media-test-"));
  writeFileSync(join(workDir, "notesmax.conf"), "[ai]\nenabled=false\n", "utf8");
  fakeBinDir = join(workDir, "bin");
  emptyBinDir = join(workDir, "empty-bin");
  mkdirSync(fakeBinDir, { recursive: true });
  mkdirSync(emptyBinDir, { recursive: true });
  const playerctlPath = join(fakeBinDir, "playerctl");
  writeFileSync(playerctlPath, FAKE_PLAYERCTL, "utf8");
  chmodSync(playerctlPath, 0o755);
  stateFile = join(workDir, "media.tsv");
  logFile = join(workDir, "playerctl.log");
  setPcMetadata("Playing\tSong Title\tArtist Name\tAlbum Name\t12500000\n");
  clearLog();

  originalPath = process.env.PATH ?? "";
  process.env.PATH = `${fakeBinDir}:${originalPath}`;
  process.env.FAKE_PLAYERCTL_LOG = logFile;
  process.env.FAKE_PLAYERCTL_STATE = stateFile;
  delete process.env.FAKE_PLAYERCTL_EXIT;
  process.env.NOTESMAX_MEDIA_POLL_MS = "30";
  delete process.env.NOTESMAX_PLAYERCTL;

  setupDaemon();
});

afterEach(() => {
  daemon?.stop();
  daemon = null;
  process.env.PATH = originalPath;
  delete process.env.FAKE_PLAYERCTL_LOG;
  delete process.env.FAKE_PLAYERCTL_STATE;
  delete process.env.FAKE_PLAYERCTL_EXIT;
  delete process.env.NOTESMAX_MEDIA_POLL_MS;
  delete process.env.NOTESMAX_PLAYERCTL;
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
  return { Authorization: `Bearer ${deviceToken}`, "Content-Type": "application/json" };
}

describe("media helpers", () => {
  test("parseMediaCommand accepts the four actions and validates positionMs", () => {
    expect(parseMediaCommand({ action: "playPause" })).toEqual({ action: "playPause" });
    expect(parseMediaCommand({ action: "next", positionMs: 1500.9 })).toEqual({
      action: "next",
      positionMs: 1500,
    });
    expect(parseMediaCommand({ action: "stop", positionMs: null })).toEqual({ action: "stop" });
    expect(parseMediaCommand({ action: "prev", positionMs: MAX_MEDIA_POSITION_MS })).toEqual({
      action: "prev",
      positionMs: MAX_MEDIA_POSITION_MS,
    });
    expect(parseMediaCommand({ action: "pause" })).toBeNull();
    expect(parseMediaCommand({ action: "next", positionMs: -1 })).toBeNull();
    expect(parseMediaCommand({ action: "next", positionMs: MAX_MEDIA_POSITION_MS + 1 })).toBeNull();
    expect(parseMediaCommand({ action: "next", positionMs: "10" })).toBeNull();
    expect(parseMediaCommand({ action: "next", extra: true })).toBeNull();
    expect(parseMediaCommand(null)).toBeNull();
    expect(parseMediaCommand(["next"])).toBeNull();
  });

  test("playerctlCommandArgv maps actions and positions to argv lists", () => {
    expect(playerctlCommandArgv("playPause")).toEqual([["play-pause"]]);
    expect(playerctlCommandArgv("next")).toEqual([["next"]]);
    expect(playerctlCommandArgv("prev")).toEqual([["previous"]]);
    expect(playerctlCommandArgv("stop")).toEqual([["stop"]]);
    expect(playerctlCommandArgv("playPause", 12500)).toEqual([
      ["play-pause"],
      ["position", "12.500"],
    ]);
  });

  test("parsePlayerctlMetadata maps playerctl output and idle states", () => {
    expect(parsePlayerctlMetadata("Playing\tSong\tArtist\tAlbum\t22000020\n")).toEqual({
      title: "Song",
      artist: "Artist",
      album: "Album",
      playing: true,
      positionMs: 22000,
    });
    expect(parsePlayerctlMetadata("Paused\tSong\t\t\t\n")).toEqual({
      title: "Song",
      playing: false,
    });
    expect(parsePlayerctlMetadata("Stopped\tSong\tArtist\t\t1500\n")).toEqual({
      title: "Song",
      artist: "Artist",
      playing: false,
      positionMs: 1,
    });
    expect(parsePlayerctlMetadata("Stopped\t\t\t\t0\n")).toBeNull();
    expect(parsePlayerctlMetadata("")).toBeNull();
    expect(parsePlayerctlMetadata("\n\n")).toBeNull();
    expect(parsePlayerctlMetadata("Playing\t\t\t\t\n")).toEqual({ playing: true });
    // The metadata format uses real tabs so playerctl does not print a literal backslash-t.
    expect(PLAYERCTL_METADATA_FORMAT).toContain("\t");
    expect(PLAYERCTL_METADATA_FORMAT).not.toContain("\\t");
  });
});

describe("media endpoints on the daemon", () => {
  test("media routes require device auth and the local admin gate", async () => {
    const paired = await pairPhone();
    const noAuth = await fetch(`${baseUrl}/api/media/command`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action: "playPause" }),
    });
    expect(noAuth.status).toBe(401);
    const localWithoutToken = await fetch(`${baseUrl}/local/media`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ deviceId: paired.deviceId, action: "playPause" }),
    });
    expect(localWithoutToken.status).toBe(401);
    expect(commandLog()).toEqual([]);
  });

  test("phone media.state and PC playerctl state are exposed while a phone polls", async () => {
    const paired = await pairPhone();
    const phone = phoneAuth(paired.deviceToken);

    const stateRes = await fetch(`${baseUrl}/api/events`, {
      method: "POST",
      headers: phone,
      body: JSON.stringify({
        type: "media.state",
        data: {
          title: "Phone Song",
          artist: "Phone Artist",
          album: "Phone Album",
          playing: true,
          positionMs: 42000,
          canNext: true,
          canPrev: false,
        },
      }),
    });
    expect(stateRes.status).toBe(200);

    // Without an open phone poll the PC media provider is never invoked.
    clearLog();
    await Bun.sleep(120);
    expect(commandLog()).toEqual([]);

    const phonePoll = fetch(`${baseUrl}/api/events?since=0&timeout=600`, {
      headers: { Authorization: `Bearer ${paired.deviceToken}` },
    });
    await waitFor(() => rawLog().some((l) => l.startsWith("metadata|")));
    const devicesRes = await fetch(`${baseUrl}/local/devices`, { headers: localAuth });
    // Playerctl gets a moment to fill pcState on the first poll tick.
    let desktopMedia: Record<string, unknown> | null = null;
    for (let i = 0; i < 40; i++) {
      const body = (await (
        await fetch(`${baseUrl}/local/devices`, { headers: localAuth })
      ).json()) as { desktop: { media: Record<string, unknown> | null } };
      desktopMedia = body.desktop.media;
      if (desktopMedia) break;
      await Bun.sleep(25);
    }
    expect(desktopMedia).toEqual({
      title: "Song Title",
      artist: "Artist Name",
      album: "Album Name",
      playing: true,
      positionMs: 12500,
    });

    const phoneDevices = (await (
      await fetch(`${baseUrl}/api/devices`, {
        headers: { Authorization: `Bearer ${paired.deviceToken}` },
      })
    ).json()) as { media: Record<string, unknown>; capabilities: string[] };
    expect(phoneDevices.capabilities).toContain("media");
    expect(phoneDevices.media).toMatchObject({
      title: "Song Title",
      artist: "Artist Name",
      playing: true,
      positionMs: 12500,
    });

    const devicesBody = (await devicesRes.json()) as {
      devices: Array<{ media: Record<string, unknown> }>;
    };
    expect(devicesBody.devices[0].media).toEqual({
      title: "Phone Song",
      artist: "Phone Artist",
      album: "Phone Album",
      playing: true,
      positionMs: 42000,
      canNext: true,
      canPrev: false,
    });

    // The playerctl poll stops when the phone's poll ends and PC media clears.
    await phonePoll;
    await waitFor(() => commandLog().length === 0);
    clearLog();
    await Bun.sleep(120);
    expect(commandLog()).toEqual([]);
    const afterIdle = (await (
      await fetch(`${baseUrl}/local/devices`, { headers: localAuth })
    ).json()) as { desktop: { media: unknown } };
    expect(afterIdle.desktop.media).toBeNull();
  });

  test("phone media.command runs playerctl argv and returns the refreshed PC state", async () => {
    const paired = await pairPhone();
    const phone = {
      Authorization: `Bearer ${paired.deviceToken}`,
      "Content-Type": "application/json",
    };
    setPcMetadata("Playing\tNow Playing\tThe Band\t\t22000020\n");
    const phonePoll = fetch(`${baseUrl}/api/events?since=0&timeout=1500`, {
      headers: { Authorization: `Bearer ${paired.deviceToken}` },
    });
    const send = (body: unknown) =>
      fetch(`${baseUrl}/api/media/command`, {
        method: "POST",
        headers: phone,
        body: JSON.stringify(body),
      });

    const playPause = await send({ action: "playPause" });
    expect(playPause.status).toBe(200);
    const playPauseBody = (await playPause.json()) as {
      ok: boolean;
      media: Record<string, unknown>;
    };
    expect(playPauseBody.ok).toBe(true);
    expect(playPauseBody.media).toEqual({
      title: "Now Playing",
      artist: "The Band",
      playing: true,
      positionMs: 22000,
    });

    expect((await send({ action: "next" })).status).toBe(200);
    expect((await send({ action: "prev" })).status).toBe(200);
    expect((await send({ action: "stop" })).status).toBe(200);
    expect((await send({ action: "playPause", positionMs: 12500 })).status).toBe(200);
    expect(commandLog()).toEqual([
      "play-pause",
      "next",
      "previous",
      "stop",
      "play-pause",
      "position|12.500",
    ]);

    expect((await send({ action: "pause" })).status).toBe(400);
    expect((await send({ action: "next", extra: 1 })).status).toBe(400);
    expect((await send({ action: "next", positionMs: -5 })).status).toBe(400);
    expect((await send({ action: "next", positionMs: 1e12 })).status).toBe(400);
    const notJson = await fetch(`${baseUrl}/api/media/command`, {
      method: "POST",
      headers: phone,
      body: "{nope",
    });
    expect(notJson.status).toBe(400);
    const tooBig = await fetch(`${baseUrl}/api/media/command`, {
      method: "POST",
      headers: phone,
      body: JSON.stringify({ action: "next", pad: "x".repeat(5000) }),
    });
    expect(tooBig.status).toBe(413);

    await phonePoll;
  });

  test("media.command reports unavailable when playerctl is missing and fails on errors", async () => {
    const paired = await pairPhone();
    const phone = phoneAuth(paired.deviceToken);
    const send = (body: unknown) =>
      fetch(`${baseUrl}/api/media/command`, {
        method: "POST",
        headers: phone,
        body: JSON.stringify(body),
      });

    const realPath = process.env.PATH;
    process.env.PATH = emptyBinDir;
    try {
      const missing = await send({ action: "playPause" });
      expect(missing.status).toBe(503);
      expect(await missing.json()).toEqual({ error: "playerctl not available" });
    } finally {
      process.env.PATH = realPath ?? "";
    }

    process.env.FAKE_PLAYERCTL_EXIT = "1";
    try {
      const failed = await send({ action: "next" });
      expect(failed.status).toBe(502);
      expect(await failed.json()).toEqual({ error: "fake playerctl failure" });
    } finally {
      delete process.env.FAKE_PLAYERCTL_EXIT;
    }
  });

  test("POST /local/media emits a targeted media.command to the phone", async () => {
    const first = await pairPhone("First");
    const second = await pairPhone("Second");
    const firstPoll = fetch(`${baseUrl}/api/events?since=0&timeout=3000`, {
      headers: { Authorization: `Bearer ${first.deviceToken}` },
    }).then((r) => r.json() as Promise<{ events: Array<Record<string, unknown>>; cursor: number }>);
    const secondPoll = fetch(`${baseUrl}/api/events?since=0&timeout=800`, {
      headers: { Authorization: `Bearer ${second.deviceToken}` },
    }).then((r) => r.json() as Promise<{ events: Array<Record<string, unknown>>; cursor: number }>);

    const post = (body: unknown) =>
      fetch(`${baseUrl}/local/media`, {
        method: "POST",
        headers: { "Content-Type": "application/json", ...localAuth },
        body: JSON.stringify(body),
      });

    expect((await post({ deviceId: first.deviceId, action: "pause" })).status).toBe(400);
    expect((await post({ action: "next" })).status).toBe(400);
    expect((await post({ deviceId: first.deviceId, action: "next", extra: 1 })).status).toBe(400);
    expect((await post({ deviceId: "", action: "next" })).status).toBe(400);

    const res = await post({ deviceId: first.deviceId, action: "playPause", positionMs: 5000 });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { ok: boolean; seq: number };
    expect(body.ok).toBe(true);
    expect(body.seq).toBe(1);

    const polled = await firstPoll;
    expect(polled.cursor).toBe(1);
    expect(polled.events).toHaveLength(1);
    expect(polled.events[0]).toMatchObject({
      seq: 1,
      from: "desktop",
      to: first.deviceId,
      type: "media.command",
      data: { action: "playPause", positionMs: 5000 },
    });

    const other = await secondPoll;
    expect(other.events).toEqual([]);
    expect(other.cursor).toBe(1);

    // Without positionMs the event carries only the action.
    const plain = await post({ deviceId: first.deviceId, action: "next" });
    expect(plain.status).toBe(200);
    const plainPoll = await fetch(`${baseUrl}/api/events?since=1&timeout=500`, {
      headers: { Authorization: `Bearer ${first.deviceToken}` },
    });
    const plainBody = (await plainPoll.json()) as { events: Array<Record<string, unknown>> };
    expect(plainBody.events).toHaveLength(1);
    expect(plainBody.events[0]).toMatchObject({
      type: "media.command",
      data: { action: "next" },
    });
    expect(plainBody.events[0].data).toEqual({ action: "next" });
  });

  test("NOTESMAX_PLAYERCTL overrides the playerctl binary", async () => {
    const paired = await pairPhone();
    process.env.NOTESMAX_PLAYERCTL = join(fakeBinDir, "playerctl");
    const res = await fetch(`${baseUrl}/api/media/command`, {
      method: "POST",
      headers: phoneAuth(paired.deviceToken),
      body: JSON.stringify({ action: "stop" }),
    });
    expect(res.status).toBe(200);
    expect(commandLog()).toEqual(["stop"]);
  });
});
