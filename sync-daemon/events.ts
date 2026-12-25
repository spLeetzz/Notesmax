/**
 * Ephemeral in-memory event hub for the notesmex sync daemon.
 *
 * One ordered ring buffer (256 events, 10-minute TTL) shared by every
 * connected client. Each event carries a monotonic per-boot `seq`, a
 * daemon-assigned `from`, and a `to` address: either the desktop stream
 * ("desktop") or a paired device id. Clients read through long-poll
 * (`wait`) or cursor snapshots (`snapshot`); publishing wakes only the
 * waiters addressed by the event.
 *
 * The hub holds no secrets on disk and never logs event payloads.
 */

export const EVENT_RING_CAPACITY = 256;
export const EVENT_TTL_MS = 10 * 60 * 1000;
export const MAX_LONG_POLLS_PER_IDENTITY = 4;
export const DEFAULT_LONG_POLL_TIMEOUT_MS = 25_000;
export const MAX_LONG_POLL_TIMEOUT_MS = 30_000;

/** Address of the desktop's event stream (the only local identity). */
export const DESKTOP_IDENTITY = "desktop";

export interface EventEnvelope {
  seq: number;
  tsMs: number;
  from: string;
  to: string;
  type: string;
  data: unknown;
}

export interface EventWaitResult {
  events: EventEnvelope[];
  cursor: number;
  resync: boolean;
  /** True when the poll was evicted because the identity already had the max open polls. */
  conflict?: boolean;
  /** True when the hub was closed while the wait was pending (daemon stopping). */
  closed?: boolean;
}

export interface EventHubOptions {
  capacity?: number;
  ttlMs?: number;
  now?: () => number;
  maxWaitersPerIdentity?: number;
}

type EventListener = (event: EventEnvelope) => void;

interface Waiter {
  identity: string;
  since: number;
  order: number;
  resolve: (result: EventWaitResult) => void;
  timer: ReturnType<typeof setTimeout> | null;
  done: boolean;
}

export class EventHub {
  private readonly ring: EventEnvelope[] = [];
  private readonly waiters = new Set<Waiter>();
  private readonly listeners = new Set<EventListener>();
  private readonly capacity: number;
  private readonly ttlMs: number;
  private readonly now: () => number;
  private readonly maxWaitersPerIdentity: number;
  private seqCounter = 0;
  /** Highest seq ever evicted from the ring (by TTL or capacity). */
  private evictedBelow = 0;
  private waiterCounter = 0;
  private closed = false;

  constructor(options: EventHubOptions = {}) {
    this.capacity = Math.max(1, options.capacity ?? EVENT_RING_CAPACITY);
    this.ttlMs = Math.max(0, options.ttlMs ?? EVENT_TTL_MS);
    this.now = options.now ?? (() => Date.now());
    this.maxWaitersPerIdentity = Math.max(1, options.maxWaitersPerIdentity ?? MAX_LONG_POLLS_PER_IDENTITY);
  }

  /** Latest published seq (0 before the first publish). */
  get latestSeq(): number {
    return this.seqCounter;
  }

  /** Number of events currently retained in the ring. */
  get size(): number {
    this.prune(this.now());
    return this.ring.length;
  }

  /** Subscribe to every published event (feature modules use this). */
  onEvent(listener: EventListener): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  /**
   * Publish an event. `to` defaults to the desktop stream; pass a device
   * id for a targeted desktop -> phone event. `from` is assigned by the
   * daemon from the authenticated identity, never by a client.
   */
  publish(from: string, type: string, data: unknown, to: string = DESKTOP_IDENTITY): EventEnvelope {
    const tsMs = this.now();
    this.prune(tsMs);
    const event: EventEnvelope = { seq: ++this.seqCounter, tsMs, from, to, type, data };
    this.ring.push(event);
    while (this.ring.length > this.capacity) {
      const dropped = this.ring.shift();
      if (dropped && dropped.seq > this.evictedBelow) this.evictedBelow = dropped.seq;
    }
    for (const listener of [...this.listeners]) {
      try {
        listener(event);
      } catch {
        // A failing listener must never break publishing or other listeners.
      }
    }
    this.wakeFor(event.to);
    return event;
  }

  /**
   * Synchronous snapshot of retained events addressed to `to` with seq >
   * `since`. `resync` is set when the client's cursor cannot be continued
   * (events were evicted from the ring, or the daemon restarted and the
   * cursor is ahead of this boot's sequence); in that case every retained
   * event for the identity is returned and the cursor jumps to the latest.
   */
  snapshot(since: number, to: string = DESKTOP_IDENTITY): EventWaitResult {
    this.prune(this.now());
    const latest = this.seqCounter;
    const resync = since > latest || since < this.evictedBelow;
    const events = this.ring.filter((e) => e.to === to && (resync || e.seq > since));
    return { events, cursor: latest, resync };
  }

  /**
   * Long-poll until at least one event addressed to `to` with seq > `since`
   * exists, or `timeoutMs` elapses. A fifth concurrent waiter for the same
   * identity evicts the oldest one, which resolves with `conflict: true`.
   */
  wait(since: number, to: string = DESKTOP_IDENTITY, timeoutMs: number = DEFAULT_LONG_POLL_TIMEOUT_MS): Promise<EventWaitResult> {
    if (this.closed) {
      return Promise.resolve({ events: [], cursor: this.seqCounter, resync: false, closed: true });
    }
    const initial = this.snapshot(since, to);
    if (initial.events.length > 0 || initial.resync) return Promise.resolve(initial);
    const timeout = Math.max(0, Math.min(Math.floor(timeoutMs), MAX_LONG_POLL_TIMEOUT_MS));
    if (timeout === 0) return Promise.resolve(initial);

    const existing = [...this.waiters].filter((w) => w.identity === to && !w.done);
    if (existing.length >= this.maxWaitersPerIdentity) {
      existing.sort((a, b) => a.order - b.order);
      this.finish(existing[0], {
        events: [],
        cursor: this.seqCounter,
        resync: false,
        conflict: true,
      });
    }

    return new Promise<EventWaitResult>((resolve) => {
      const waiter: Waiter = {
        identity: to,
        since,
        order: ++this.waiterCounter,
        resolve,
        timer: null,
        done: false,
      };
      waiter.timer = setTimeout(() => {
        this.finish(waiter, { events: [], cursor: this.seqCounter, resync: false });
      }, timeout);
      (waiter.timer as unknown as { unref?: () => void }).unref?.();
      this.waiters.add(waiter);
    });
  }

  /** Resolve every pending wait as closed; used when the daemon stops. */
  closeAll(): void {
    this.closed = true;
    for (const waiter of [...this.waiters]) {
      this.finish(waiter, { events: [], cursor: this.seqCounter, resync: false, closed: true });
    }
  }

  private finish(waiter: Waiter, result: EventWaitResult): void {
    if (waiter.done) return;
    waiter.done = true;
    if (waiter.timer) clearTimeout(waiter.timer);
    this.waiters.delete(waiter);
    waiter.resolve(result);
  }

  private wakeFor(identity: string): void {
    for (const waiter of [...this.waiters]) {
      if (waiter.done || waiter.identity !== identity) continue;
      const snapshot = this.snapshot(waiter.since, waiter.identity);
      if (snapshot.events.length > 0 || snapshot.resync) this.finish(waiter, snapshot);
    }
  }

  private prune(nowMs: number): void {
    while (this.ring.length > 0 && nowMs - this.ring[0].tsMs > this.ttlMs) {
      const dropped = this.ring.shift();
      if (dropped && dropped.seq > this.evictedBelow) this.evictedBelow = dropped.seq;
    }
  }
}

export interface ParsedEventPollQuery {
  ok: boolean;
  since: number;
  timeoutMs: number;
  error?: string;
}

/** Parse `?since=<seq>&timeout=<ms>` for the long-poll endpoints. */
export function parseEventPollQuery(url: URL): ParsedEventPollQuery {
  const sinceRaw = url.searchParams.get("since");
  let since = 0;
  if (sinceRaw !== null && sinceRaw.trim() !== "") {
    const trimmed = sinceRaw.trim();
    if (!/^\d+$/.test(trimmed)) return { ok: false, since: 0, timeoutMs: 0, error: "Invalid since" };
    since = Number(trimmed);
    if (!Number.isSafeInteger(since)) return { ok: false, since: 0, timeoutMs: 0, error: "Invalid since" };
  }
  const timeoutRaw = url.searchParams.get("timeout");
  let timeoutMs = DEFAULT_LONG_POLL_TIMEOUT_MS;
  if (timeoutRaw !== null && timeoutRaw.trim() !== "") {
    const trimmed = timeoutRaw.trim();
    if (!/^\d+$/.test(trimmed)) return { ok: false, since: 0, timeoutMs: 0, error: "Invalid timeout" };
    timeoutMs = Math.min(Number(trimmed), MAX_LONG_POLL_TIMEOUT_MS);
  }
  return { ok: true, since, timeoutMs };
}
