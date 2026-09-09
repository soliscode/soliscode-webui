/**
 * Worker-hosted panel-linking context bus (ADR-0016; components/frontend/panel-linking.md).
 *
 * Link **channels** carrying FDC3-style **Context Data** — one per panel instance since ADR-0031,
 * so joining one means following that panel. Each channel retains the latest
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
  /** Members on this channel: `memberKey (windowId, panelId) → owning window port`. */
  readonly members: Map<string, P>;
}

// A member's identity is (windowId, panelId), NOT panelId alone: two windows that open the same panel id
// and join the same channel are distinct members, not a last-writer-wins collision (issue #58). windowId is
// a UUID (no NUL), so a NUL separator keys them unambiguously; removePort/leave operate on the key directly.
function memberKey(windowId: string, panelId: string): string {
  return `${windowId}\u0000${panelId}`;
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
  /**
   * Reverse index `memberKey (windowId, panelId) → the channels it is on`, so leave and the port reap
   * resolve memberships without scanning every channel.
   *
   * A **set**, not a single channel (ADR-0031): a panel is about to be able to follow several source
   * panels at once, which is several channels at once. While the colour palette is still the model
   * every set holds at most one entry, and the palette's own "switch colours" is now an explicit
   * leave-then-join by the caller rather than a side effect of {@link join}.
   */
  private readonly memberChannels = new Map<string, Set<ChannelId>>();

  /**
   * @param onSources Optional sink notified whenever a panel's SOURCE COUNT changes (join/leave/
   * removePort), with how many channels it is now on — the worker feeds it the `client.link.sources`
   * distribution (doc 10; a distribution, not a gauge).
   *
   * Fan-IN, not fan-out, and dimensionless. Until ADR-0031 this reported each CHANNEL's member count
   * tagged with the channel id, which worked while channels were a fixed palette of six. A channel is
   * now named after a panel instance — unbounded, and user-influenced — so the tag could not survive:
   * the server allow-listed it against the palette and would have bucketed every sample to `other`,
   * leaving a dimension that reports while dimensioning nothing.
   */
  constructor(private readonly onSources?: (count: number) => void) {}

  /**
   * Add a channel to a panel's memberships, then replay each retained type to it so it syncs at once.
   *
   * **Additive** (ADR-0031): it no longer leaves the panel's prior channel first. That implicit leave
   * was what made a colour SWITCH work, so the caller now does it explicitly — see
   * `link-membership.ts`. Joining {@link CHANNEL_NONE} still leaves everything, because "none" is the
   * palette's unlinked sentinel rather than a channel; slice 3 deletes the sentinel along with the
   * palette.
   */
  join(windowId: string, panelId: string, channel: ChannelId, port: P): void {
    if (channel === CHANNEL_NONE) {
      this.leave(windowId, panelId);
      return;
    }
    const key = memberKey(windowId, panelId);
    const state = this.ensure(channel);
    state.members.set(key, port);
    let channels = this.memberChannels.get(key);
    if (channels === undefined) {
      channels = new Set();
      this.memberChannels.set(key, channels);
    }
    channels.add(channel);
    this.onSources?.(channels.size);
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
        originWindow: '',
        target: panelId,
      });
    }
  }

  /**
   * Remove a panel from EVERY channel it is on (idempotent) — the panel is going away, or is being
   * unlinked wholesale. Retained context survives for other members.
   */
  leave(windowId: string, panelId: string): void {
    const key = memberKey(windowId, panelId);
    for (const channel of [...(this.memberChannels.get(key) ?? [])]) {
      this.removeMembership(key, channel);
    }
  }

  /** Remove a panel from ONE channel (idempotent), leaving its other memberships alone. */
  leaveChannel(windowId: string, panelId: string, channel: ChannelId): void {
    this.removeMembership(memberKey(windowId, panelId), channel);
  }

  /**
   * A panel broadcasts a context on a NAMED channel: set that channel's retained context **for the
   * context's type** and fan out to every member port. A context equal to the retained one is
   * de-duped (no retain, no fan-out — the echo/loop backstop). The origin's own port still receives
   * it (it may host sibling panels) — the window proxy excludes only the origin **panel in the origin
   * window** by (`originWindow`, `origin`), so a same-id panel in another window still receives it.
   *
   * The channel is an ARGUMENT, not resolved from the broadcaster's membership (ADR-0031). It used to
   * be resolved, which worked only while a panel was on exactly one channel; a panel that follows
   * several sources is on several, and "the channel this panel is on" stops naming anything. From
   * slice 3 the answer is the panel's OWN channel, which it need not be a member of at all — so the
   * emitter's channel has to cross the window→worker boundary rather than be inferred here.
   *
   * The channel is created if absent, so a source with no listeners yet still RETAINS: the first
   * panel to link to it then syncs immediately from the replay, which is the whole point of
   * retention and the moment a user is most likely to be watching.
   */
  broadcast(
    windowId: string,
    panelId: string,
    channel: ChannelId,
    context: Context,
    cause: string
  ): void {
    if (channel === CHANNEL_NONE) {
      return; // the unlinked sentinel is not a channel; nothing to retain it on
    }
    const state = this.ensure(channel);
    const prev = state.contextByType.get(context.type);
    if (prev !== undefined && canonicalJson(prev) === canonicalJson(context)) {
      return;
    }
    state.contextByType.set(context.type, context);
    this.fanOut(state, {
      kind: 'linkContext',
      channel,
      contextType: context.type,
      context,
      cause,
      origin: panelId,
      originWindow: windowId,
    });
  }

  /**
   * Deliver a panel EVENT: fan out to the channel's existing members and do nothing else (ADR-0032).
   *
   * A strict subset of {@link broadcast}, and every line it omits is omitted on purpose, because
   * context is STATE and an event is not:
   *
   * - `channels.get`, never {@link ensure} — broadcasting to nobody must create nothing. `broadcast`
   *   ensures, and the idle-drop in {@link removeMembership} requires BOTH members and retained
   *   context to be empty, so a channel that has ever retained is never reclaimed. Today that leak
   *   is bounded by app metadata (only a declared `emits` retains); a retained framework event would
   *   have made every table panel a user ever clicks leak a `ChannelState` keyed by an instance id
   *   re-minted on every reopen, in a worker that outlives every window.
   * - no `contextByType` write — so nothing to retain, supersede, or REPLAY to a joiner. A log that
   *   showed a stale click at the top the moment it linked would be worse than showing nothing.
   * - no de-dupe — two identical clicks are two events. That is the entire point, and it is why the
   *   payload does NOT carry a nonce to defeat de-dupe: a nonce would work by side effect, leave
   *   retention and the leak untouched, and die silently the day someone tidied the field away.
   *
   * `cause` is fixed rather than a parameter: an event is never a replay, and there is no other
   * cause it could carry.
   */
  event(windowId: string, panelId: string, channel: ChannelId, context: Context): void {
    // No CHANNEL_NONE guard here, unlike `broadcast`: `join` refuses the sentinel and `broadcast`
    // returns before `ensure`, so `channels` can never hold a `'none'` entry — the `.get` below IS
    // the refusal. An explicit guard would be a branch no test could take, which is
    // indistinguishable from a branch that works.
    const state = this.channels.get(channel);
    if (state === undefined) {
      return; // nobody is listening, and asking who would create the channel
    }
    this.fanOut(state, {
      kind: 'linkContext',
      channel,
      contextType: context.type,
      context,
      cause: 'event',
      origin: panelId,
      originWindow: windowId,
    });
  }

  /**
   * Push one message to each member PORT exactly once.
   *
   * Shared by both delivery classes rather than copied: the per-port de-duplication and the message
   * shape are precisely the parts that must stay identical, and a second copy is how the next field
   * added reaches one class and not the other.
   */
  private fanOut(state: ChannelState<P>, message: LinkContextMessage): void {
    const fanned = new Set<P>();
    for (const port of state.members.values()) {
      if (fanned.has(port)) {
        continue; // a window with several panels on this channel gets one push, filtered per-panel
      }
      fanned.add(port);
      port.postMessage(message);
    }
  }

  /** Whether a channel exists at all — the seam that makes "an event creates nothing" assertable. */
  hasChannel(channel: ChannelId): boolean {
    return this.channels.has(channel);
  }

  /** The channel's retained context for a type (worker-internal / test accessor; FDC3 current-context). */
  current(channel: ChannelId, type: string): Context | undefined {
    return this.channels.get(channel)?.contextByType.get(type);
  }

  /**
   * Leave every panel hosted by a port — called when a window/port goes away (its `portClosing` or a
   * disconnect), to drop stale members that would otherwise fan to a dead port. Keying by (windowId,
   * panelId) means a reloaded window (new id) no longer self-heals the old members via re-join, so this
   * reap is load-bearing, not just hygiene (issue #58). Iterates by stored port identity.
   */
  removePort(port: P): void {
    for (const [key, channels] of [...this.memberChannels]) {
      for (const channel of [...channels]) {
        if (this.channels.get(channel)?.members.get(key) === port) {
          this.removeMembership(key, channel);
        }
      }
    }
  }

  /** Drop one (windowId, panelId) member from ONE channel; drops a now-idle channel. */
  private removeMembership(key: string, channel: ChannelId): void {
    const channels = this.memberChannels.get(key);
    if (channels === undefined || !channels.delete(channel)) {
      return;
    }
    if (channels.size === 0) {
      this.memberChannels.delete(key);
    }
    const state = this.channels.get(channel);
    if (!state) {
      return;
    }
    state.members.delete(key);
    this.onSources?.(channels.size);
    // Drop a fully-idle channel so retention doesn't leak; the next join recreates it empty.
    if (state.members.size === 0 && state.contextByType.size === 0) {
      this.channels.delete(channel);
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
