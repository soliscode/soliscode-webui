/**
 * Worker-hosted panel-linking context bus (ADR-0016; components/frontend/panel-linking.md).
 *
 * Colored link **channels** carrying FDC3-style **Context Data**: each channel retains the latest
 * context **per type** (an `fdc3.instrument` and an `fdc3.timeRange` coexist), replays the retained
 * set to a joining panel, and fans a broadcast out to every other panel on the channel across all
 * windows. Echo/loop safety is **origin exclusion** (a panel never receives its own broadcast) plus
 * **de-dupe** (a context equal — by `type` + canonical JSON — to the retained one is dropped), so a
 * bidirectional link converges with no ping-pong even if a reaction re-emits.
 *
 * This is the **worker-side** core: pure logic over an injected port set, so it unit-tests without a
 * real SharedWorker. It is the only new piece the bus needs — the signal rides the existing
 * cross-window port fan-out (the path used by status/auth/metadata) and adds **no SWP frame** (doc 08
 * unchanged). The window-side proxy (client.ts) routes the pushes to per-panel listeners.
 */
import type { ChannelId, Context, LinkContextMessage } from './status.js';

/** The unlinked sentinel channel: joining it is a no-op leave (the panel shares no context). */
export const CHANNEL_NONE: ChannelId = 'none';

/** The minimal port the bus pushes to — `MessagePort` satisfies it; tests pass a fake. */
export interface LinkPort {
  postMessage(message: LinkContextMessage): void;
}

interface ChannelState<P extends LinkPort> {
  /** Latest context per `type` (FDC3 current-context is type-aware). */
  readonly contextByType: Map<string, Context>;
  /** Members on this channel: `panelId → owning window port` (a window may host several panels). */
  readonly members: Map<string, P>;
}

/** Stable JSON with recursively-sorted keys, so de-dupe compares contexts by value not key order. */
function canonicalJson(value: unknown): string {
  if (value === undefined) {
    return 'undefined'; // JSON.stringify(undefined) is undefined; treat it as its own canonical token
  }
  if (value === null || typeof value !== 'object') {
    return JSON.stringify(value);
  }
  if (Array.isArray(value)) {
    return `[${value.map(canonicalJson).join(',')}]`;
  }
  const obj = value as Record<string, unknown>;
  return `{${Object.keys(obj)
    .sort()
    .map((k) => `${JSON.stringify(k)}:${canonicalJson(obj[k])}`)
    .join(',')}}`;
}

/**
 * The channel registry + retention + fan-out. Generic over the port type so it can be driven with a
 * fake port in tests; the worker instantiates it with real `MessagePort`s.
 */
export class LinkBusCore<P extends LinkPort = LinkPort> {
  private readonly channels = new Map<ChannelId, ChannelState<P>>();
  /** Reverse index `panelId → channel` so leave/broadcast resolve a panel's channel in O(1). */
  private readonly panelChannel = new Map<string, ChannelId>();

  /**
   * @param onMembers Optional sink notified whenever a channel's member count changes (join/leave/
   * removePort), with the channel id + its new count — the worker feeds it the `client.link.members`
   * gauge (doc 10). Pure logic otherwise; tests omit it.
   */
  constructor(private readonly onMembers?: (channel: ChannelId, count: number) => void) {}

  /**
   * Join a panel to a channel (leaving any prior one), then replay each retained type to it so it
   * syncs at once. Joining {@link CHANNEL_NONE} just leaves (unlinked panels share no context).
   */
  join(panelId: string, channel: ChannelId, port: P): void {
    this.leave(panelId);
    if (channel === CHANNEL_NONE) {
      return;
    }
    const state = this.ensure(channel);
    state.members.set(panelId, port);
    this.panelChannel.set(panelId, channel);
    this.onMembers?.(channel, state.members.size);
    // Replay-on-join: deliver each retained type to *this* panel only (targeted), so a fresh member
    // (or one restored into its channel) immediately reflects the channel's current context.
    for (const [contextType, context] of state.contextByType) {
      port.postMessage({
        kind: 'linkContext',
        channel,
        contextType,
        context,
        cause: 'replay',
        origin: '',
        target: panelId,
      });
    }
  }

  /** Remove a panel from its channel (idempotent). Retained context survives for other members. */
  leave(panelId: string): void {
    const channel = this.panelChannel.get(panelId);
    if (channel === undefined) {
      return;
    }
    this.panelChannel.delete(panelId);
    const state = this.channels.get(channel);
    if (!state) {
      return;
    }
    state.members.delete(panelId);
    this.onMembers?.(channel, state.members.size);
    // Drop a fully-idle channel so retention doesn't leak; the next join recreates it empty.
    if (state.members.size === 0 && state.contextByType.size === 0) {
      this.channels.delete(channel);
    }
  }

  /**
   * A panel broadcasts a context: set the channel's retained context **for that type** and fan out
   * to every member port. An unlinked panel emits nothing; a context equal to the retained one is
   * de-duped (no retain, no fan-out — the echo/loop backstop). The origin's own port still receives
   * it (it may host sibling panels) — the window proxy excludes the origin **panel** by `origin`.
   */
  broadcast(panelId: string, context: Context, cause: string): void {
    const channel = this.panelChannel.get(panelId);
    if (channel === undefined) {
      return;
    }
    const state = this.channels.get(channel);
    if (!state) {
      return;
    }
    const prev = state.contextByType.get(context.type);
    if (prev !== undefined && canonicalJson(prev) === canonicalJson(context)) {
      return;
    }
    state.contextByType.set(context.type, context);
    const fanned = new Set<P>();
    for (const port of state.members.values()) {
      if (fanned.has(port)) {
        continue; // a window with several panels on this channel gets one push, filtered per-panel
      }
      fanned.add(port);
      port.postMessage({
        kind: 'linkContext',
        channel,
        contextType: context.type,
        context,
        cause,
        origin: panelId,
      });
    }
  }

  /** The channel's retained context for a type (worker-internal / test accessor; FDC3 current-context). */
  current(channel: ChannelId, type: string): Context | undefined {
    return this.channels.get(channel)?.contextByType.get(type);
  }

  /** Leave every panel hosted by a port — called when a window/port goes away, to drop stale members. */
  removePort(port: P): void {
    for (const [panelId, channel] of [...this.panelChannel]) {
      if (this.channels.get(channel)?.members.get(panelId) === port) {
        this.leave(panelId);
      }
    }
  }

  private ensure(channel: ChannelId): ChannelState<P> {
    let state = this.channels.get(channel);
    if (!state) {
      state = { contextByType: new Map(), members: new Map() };
      this.channels.set(channel, state);
    }
    return state;
  }
}
