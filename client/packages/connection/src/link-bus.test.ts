import { describe, expect, it } from 'vitest';

import { CHANNEL_NONE, LinkBusCore, type LinkPort } from './link-bus.js';
import type { Context, LinkContextMessage } from './status.js';

class FakePort implements LinkPort {
  readonly messages: LinkContextMessage[] = [];
  postMessage(message: LinkContextMessage): void {
    this.messages.push(message);
  }
}

const inst = (ticker: string, extra: Record<string, unknown> = {}): Context => ({
  type: 'fdc3.instrument',
  id: { ticker },
  ...extra,
});

// Members key by (windowId, panelId) (issue #58). Most tests are single-window; a couple exercise two
// windows sharing a panel id. `W1`/`W2` name the windows so call sites read clearly.
const W1 = 'w1';
const W2 = 'w2';

describe('LinkBusCore', () => {
  it('fans a broadcast out to every member port, tagged with the origin panel + window', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);

    bus.broadcast(W1, 'A', 'red', inst('AAPL'), 'c1');

    // Both members (including the origin's own port — it may host sibling panels; the window proxy
    // excludes the origin *panel*) receive one push carrying origin 'A' / originWindow 'w1' and no target.
    for (const port of [a, b]) {
      expect(port.messages).toHaveLength(1);
      const msg = port.messages[0];
      expect(msg?.origin).toBe('A');
      expect(msg?.originWindow).toBe(W1);
      expect(msg?.target).toBeUndefined();
      expect(msg?.channel).toBe('red');
      expect(msg?.context).toEqual(inst('AAPL'));
      expect(msg?.cause).toBe('c1');
    }
    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
  });

  it('does not deliver across channels', () => {
    const bus = new LinkBusCore<FakePort>();
    const red = new FakePort();
    const blue = new FakePort();
    bus.join(W1, 'A', 'red', red);
    bus.join(W1, 'B', 'blue', blue);

    bus.broadcast(W1, 'A', 'red', inst('AAPL'), 'c1');

    expect(red.messages).toHaveLength(1);
    expect(blue.messages).toHaveLength(0); // a blue panel never sees red's context
  });

  it('replays each retained type to a joining panel only (targeted), with empty origin fields', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.broadcast(W1, 'A', 'red', inst('AAPL'), 'c1');
    bus.broadcast(W1, 'A', 'red', { type: 'fdc3.timeRange', range: '1D' }, 'c2');

    const late = new FakePort();
    bus.join(W1, 'LATE', 'red', late);

    // The joiner immediately gets both retained types as targeted replays — and nothing leaks to A.
    expect(late.messages).toHaveLength(2);
    for (const msg of late.messages) {
      expect(msg.target).toBe('LATE');
      expect(msg.origin).toBe('');
      expect(msg.originWindow).toBe('');
      expect(msg.cause).toBe('replay');
    }
    expect(late.messages.map((m) => m.contextType).sort()).toEqual([
      'fdc3.instrument',
      'fdc3.timeRange',
    ]);
    expect(a.messages.filter((m) => m.target !== undefined)).toHaveLength(0);
  });

  it('retains context per type independently', () => {
    const bus = new LinkBusCore<FakePort>();
    bus.join(W1, 'A', 'red', new FakePort());
    bus.broadcast(W1, 'A', 'red', inst('AAPL'), 'c1');
    bus.broadcast(W1, 'A', 'red', { type: 'fdc3.timeRange', range: '1D' }, 'c2');

    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
    expect(bus.current('red', 'fdc3.timeRange')).toEqual({ type: 'fdc3.timeRange', range: '1D' });
  });

  it('de-dupes a context equal (by value, ignoring key order) to the retained one', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);

    bus.broadcast(W1, 'A', 'red', inst('AAPL', { name: 'Apple' }), 'c1');
    expect(b.messages).toHaveLength(1);

    // Same value, different key insertion order ⇒ de-duped (no new fan-out, no retain change).
    bus.broadcast(
      W1,
      'A',
      'red',
      { id: { ticker: 'AAPL' }, name: 'Apple', type: 'fdc3.instrument' },
      'c2'
    );
    expect(b.messages).toHaveLength(1);

    // A genuine change ⇒ fans out.
    bus.broadcast(W1, 'A', 'red', inst('MSFT'), 'c3');
    expect(b.messages).toHaveLength(2);
  });

  it('an unlinked panel (channel none / never joined) emits nothing and receives nothing', () => {
    const bus = new LinkBusCore<FakePort>();
    const linked = new FakePort();
    const none = new FakePort();
    bus.join(W1, 'L', 'red', linked);
    bus.join(W1, 'N', CHANNEL_NONE, none); // a no-op leave: N is unlinked

    // An unlinked panel broadcasts on the sentinel, which is not a channel: nothing retains it and
    // nobody hears it. (The channel is now the caller's to name, so "unlinked" is expressed here
    // rather than inferred from the broadcaster having no membership.)
    bus.broadcast(W1, 'N', CHANNEL_NONE, inst('AAPL'), 'c1');
    expect(linked.messages).toHaveLength(0);
    expect(none.messages).toHaveLength(0);
    expect(bus.current('red', 'fdc3.instrument')).toBeUndefined();
    // And nothing was retained ON the sentinel either. This is the assertion that makes the guard
    // load-bearing: the three above hold with it deleted, because nobody is a member of 'none' for
    // the fan-out to reach — but `broadcast` now CREATES its channel, so without the guard 'none'
    // quietly becomes a real channel accumulating context that any later join would replay.
    expect(bus.current(CHANNEL_NONE, 'fdc3.instrument')).toBeUndefined();
  });

  it('leaving stops delivery; rejoining replays the retained context', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);
    bus.broadcast(W1, 'A', 'red', inst('AAPL'), 'c1');
    expect(b.messages).toHaveLength(1);

    bus.leave(W1, 'B');
    bus.broadcast(W1, 'A', 'red', inst('MSFT'), 'c2');
    expect(b.messages).toHaveLength(1); // B left → no more deliveries

    const b2 = new FakePort();
    bus.join(W1, 'B', 'red', b2);
    // Rejoin replays the latest retained instrument (MSFT) immediately.
    expect(b2.messages).toHaveLength(1);
    expect(b2.messages[0]?.context).toEqual(inst('MSFT'));
    expect(b2.messages[0]?.target).toBe('B');
  });

  it('switching channels is leave-then-join — the bus no longer does the leave for you', () => {
    // Until ADR-0031 `join` left the prior channel first, and a colour switch was one call. Membership
    // is now a SET (a panel may follow several sources), so the leave has to be said: the caller that
    // means "switch" leaves first, and a caller that does not gets a panel on BOTH channels. Both
    // halves are asserted here, because the failure mode of forgetting the leave is not an error —
    // it is a panel quietly receiving from a colour the user moved it off.
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);
    bus.broadcast(W1, 'A', 'red', inst('AAPL'), 'c1');
    b.messages.length = 0;

    bus.join(W1, 'B', 'blue', b); // WITHOUT a leave: B is now on red AND blue
    bus.broadcast(W1, 'A', 'red', inst('MSFT'), 'c2');
    expect(b.messages).toHaveLength(1);

    b.messages.length = 0;
    bus.leaveChannel(W1, 'B', 'red'); // the explicit leave a switch now needs
    bus.broadcast(W1, 'A', 'red', inst('IBM'), 'c3');
    expect(b.messages).toHaveLength(0);
  });

  it('removePort leaves every panel hosted by a closed window port', () => {
    const bus = new LinkBusCore<FakePort>();
    const win = new FakePort(); // one window hosting two panels on red
    const other = new FakePort();
    bus.join(W1, 'P1', 'red', win);
    bus.join(W1, 'P2', 'red', win);
    bus.join(W2, 'Q', 'red', other);
    bus.broadcast(W2, 'Q', 'red', inst('AAPL'), 'c1');
    win.messages.length = 0;

    bus.removePort(win); // window closed
    bus.broadcast(W2, 'Q', 'red', inst('MSFT'), 'c2');
    expect(win.messages).toHaveLength(0); // both P1 and P2 are gone
  });

  // Issue #58: two windows that open the SAME panel id and join the same channel are distinct members,
  // not a last-writer-wins collision — the earlier bug was `join` calling `leave(panelId)`, evicting the
  // other window's same-id panel.
  it('keeps two windows on the same panel id as distinct members (no cross-window eviction)', () => {
    const bus = new LinkBusCore<FakePort>();
    const w1 = new FakePort();
    const w2 = new FakePort();
    bus.join(W1, 'P', 'red', w1);
    bus.join(W2, 'P', 'red', w2); // same panel id, different window — must NOT evict W1's member

    bus.broadcast(W1, 'P', 'red', inst('AAPL'), 'c1');
    // Both windows' ports receive the push (the origin's own port too — the window proxy excludes the
    // origin panel in the origin window). The pre-fix bus would have dropped W1 on W2's join.
    expect(w1.messages).toHaveLength(1);
    expect(w2.messages).toHaveLength(1);
    expect(w1.messages[0]?.originWindow).toBe(W1);
    expect(w2.messages[0]?.originWindow).toBe(W1);
  });

  it('leave is window-scoped: leaving one window keeps the other window’s same-id member', () => {
    const bus = new LinkBusCore<FakePort>();
    const w1 = new FakePort();
    const w2 = new FakePort();
    bus.join(W1, 'P', 'red', w1);
    bus.join(W2, 'P', 'red', w2);

    bus.leave(W1, 'P'); // only W1's P departs
    w1.messages.length = 0;
    w2.messages.length = 0;

    bus.broadcast(W2, 'P', 'red', inst('MSFT'), 'c2');
    expect(w1.messages).toHaveLength(0); // W1's P left
    expect(w2.messages).toHaveLength(1); // W2's P survives, still a member
  });

  it('removePort reaps only the closing window’s members when two windows share a panel id', () => {
    const bus = new LinkBusCore<FakePort>();
    const w1 = new FakePort();
    const w2 = new FakePort();
    bus.join(W1, 'P', 'red', w1);
    bus.join(W2, 'P', 'red', w2);

    bus.removePort(w1); // W1's window closes
    w2.messages.length = 0;

    bus.broadcast(W2, 'P', 'red', inst('MSFT'), 'c2');
    expect(w1.messages.filter((m) => m.target === undefined)).toHaveLength(0); // W1 reaped
    expect(w2.messages).toHaveLength(1); // W2 untouched
  });

  it('reports how many SOURCES a panel follows, dimensionless (the client.link.sources distribution)', () => {
    // Fan-IN, not fan-out. Until ADR-0031 this reported each channel's member count tagged with the
    // channel id, which worked while channels were six fixed colours. A channel is now named after a
    // panel instance — unbounded and user-influenced — so the tag could not survive: the server
    // allow-lists it against the palette and would bucket every sample to `other`, leaving a
    // dimension that reports while dimensioning nothing.
    const counts: number[] = [];
    const bus = new LinkBusCore<FakePort>((count) => counts.push(count));
    const sink = new FakePort();

    bus.join(W1, 'sink', 'panel:i-1', sink);
    bus.join(W1, 'sink', 'panel:i-2', sink);
    bus.leaveChannel(W1, 'sink', 'panel:i-1');
    bus.leave(W1, 'sink');

    expect(counts).toEqual([1, 2, 1, 0]);
  });

  // Loop-suppression backstop: even if a reaction *did* re-emit (it never does in the real system —
  // reactions are link-origin and don't broadcast), the bus must converge via de-dupe + origin
  // exclusion. We model the worst case: each panel re-broadcasts (optionally normalizing) every
  // context it receives. A hard cap turns a non-converging loop into a clean test failure.
  class ReactivePort implements LinkPort {
    readonly messages: LinkContextMessage[] = [];
    react?: (message: LinkContextMessage) => void;
    postMessage(message: LinkContextMessage): void {
      this.messages.push(message);
      this.react?.(message);
    }
  }

  it('converges (no ping-pong) on a bidirectional link that echoes every context', () => {
    const bus = new LinkBusCore<ReactivePort>();
    const a = new ReactivePort();
    const b = new ReactivePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);

    let posts = 0;
    const cap = 50;
    const echo =
      (self: string) =>
      (msg: LinkContextMessage): void => {
        if (++posts > cap) {
          throw new Error('link bus failed to converge (ping-pong)');
        }
        if (msg.origin !== self && msg.target === undefined) {
          bus.broadcast(W1, self, 'red', msg.context, `${self}-echo`); // worst case: re-emit verbatim
        }
      };
    a.react = echo('A');
    b.react = echo('B');

    expect(() => {
      bus.broadcast(W1, 'A', 'red', inst('AAPL'), 'user');
    }).not.toThrow();
    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
  });

  it('converges in a bounded hop count when a reaction normalizes the context', () => {
    const bus = new LinkBusCore<ReactivePort>();
    const a = new ReactivePort();
    const b = new ReactivePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);

    let posts = 0;
    const cap = 50;
    // Normalize: upper-case the ticker. First hop changes the value (fans out); the next is a fixed
    // point (equal to retained ⇒ de-duped), so the link settles instead of oscillating.
    const reactNormalize =
      (self: string) =>
      (msg: LinkContextMessage): void => {
        if (++posts > cap) {
          throw new Error('normalizing link failed to converge');
        }
        if (msg.origin !== self && msg.target === undefined) {
          const id: Record<string, string> = msg.context.id ?? {};
          const ticker = (id.ticker ?? '').toUpperCase();
          bus.broadcast(W1, self, 'red', inst(ticker), `${self}-norm`);
        }
      };
    a.react = reactNormalize('A');
    b.react = reactNormalize('B');

    expect(() => {
      bus.broadcast(W1, 'A', 'red', inst('aapl'), 'user');
    }).not.toThrow();
    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
  });
});

describe('LinkBusCore — several channels at once (ADR-0031)', () => {
  it('joins ADDITIVELY: a second join does not evict the first', () => {
    // `join` used to leave the prior channel first, which is what made a colour SWITCH work. A panel
    // that follows several sources is on several channels, so the implicit leave had to go — and the
    // callers that meant "switch" now say so. This is the property that breaks if it comes back.
    const bus = new LinkBusCore<FakePort>();
    const sink = new FakePort();
    const red = new FakePort();
    const blue = new FakePort();
    bus.join(W1, 'sink', 'red', sink);
    bus.join(W1, 'sink', 'blue', sink);
    bus.join(W2, 'redSource', 'red', red);
    bus.join(W2, 'blueSource', 'blue', blue);

    bus.broadcast(W2, 'redSource', 'red', inst('AAPL'), 'c1');
    bus.broadcast(W2, 'blueSource', 'blue', inst('MSFT'), 'c2');

    expect(sink.messages.map((m) => m.channel)).toEqual(['red', 'blue']);
  });

  it('leaves ONE channel and keeps the others', () => {
    const bus = new LinkBusCore<FakePort>();
    const sink = new FakePort();
    const source = new FakePort();
    bus.join(W1, 'sink', 'red', sink);
    bus.join(W1, 'sink', 'blue', sink);
    bus.join(W2, 'source', 'red', source);

    bus.leaveChannel(W1, 'sink', 'blue');
    bus.broadcast(W2, 'source', 'red', inst('AAPL'), 'c1');
    expect(sink.messages).toHaveLength(1); // still on red

    bus.leaveChannel(W1, 'sink', 'red');
    bus.broadcast(W2, 'source', 'red', inst('MSFT'), 'c2');
    expect(sink.messages).toHaveLength(1); // and now on neither
  });

  it('leaves EVERY channel when no channel is named, and the port reap does the same', () => {
    // Both are the "this panel is going away" path, and a set-valued membership makes them easy to
    // get half-right: dropping one membership and leaving the panel fanned-to on the rest.
    const bus = new LinkBusCore<FakePort>();
    const sink = new FakePort();
    const source = new FakePort();
    bus.join(W1, 'sink', 'red', sink);
    bus.join(W1, 'sink', 'blue', sink);
    bus.join(W2, 'source', 'red', source);
    bus.join(W2, 'source2', 'blue', source);

    bus.leave(W1, 'sink');
    bus.broadcast(W2, 'source', 'red', inst('AAPL'), 'c1');
    bus.broadcast(W2, 'source2', 'blue', inst('MSFT'), 'c2');
    expect(sink.messages).toHaveLength(0);

    const other = new FakePort();
    bus.join(W1, 'other', 'red', other);
    bus.join(W1, 'other', 'blue', other);
    // Joining replays each channel's retained context, so measure from AFTER the joins: what the reap
    // has to stop is further fan-out, not the replay the panel was entitled to.
    const afterJoins = other.messages.length;
    bus.removePort(other);
    bus.broadcast(W2, 'source', 'red', inst('IBM'), 'c3');
    bus.broadcast(W2, 'source2', 'blue', inst('GE'), 'c4');
    expect(other.messages).toHaveLength(afterJoins);
  });

  it('retains for a channel with NO members yet, so the first panel to link syncs at once', () => {
    // The headline benefit of retention under ADR-0031: link a chart to a watchlist and it follows
    // the watchlist's CURRENT selection immediately. `broadcast` used to resolve the channel from the
    // broadcaster's own membership and bail when it had none, so a source nobody follows yet retained
    // nothing — and the very first link, the one the user is watching, showed an empty panel.
    const bus = new LinkBusCore<FakePort>();
    bus.broadcast(W1, 'source', 'red', inst('AAPL'), 'c1');
    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));

    const late = new FakePort();
    bus.join(W2, 'late', 'red', late);
    expect(late.messages).toHaveLength(1);
    expect(late.messages[0]?.context).toEqual(inst('AAPL'));
    expect(late.messages[0]?.cause).toBe('replay');
  });

  it('broadcasts on the channel it is TOLD, not one the broadcaster is on', () => {
    // The seam that makes slice 3 possible: a panel's own channel is one it never joins. If the bus
    // still inferred the channel from membership, a source that follows nobody could not emit at all.
    const bus = new LinkBusCore<FakePort>();
    const listener = new FakePort();
    bus.join(W2, 'listener', 'red', listener);

    bus.broadcast(W1, 'loner', 'red', inst('AAPL'), 'c1');

    expect(listener.messages).toHaveLength(1);
    expect(listener.messages[0]?.origin).toBe('loner');
  });
});

describe('panel events — the non-retained delivery class (ADR-0032)', () => {
  const ctx = (row: string) => ({
    type: 'chrome.panel.selection',
    origin: { panelId: 'panel.prices' },
    row: { key: row },
  });

  it('delivers TWO events for two identical clicks — the de-dupe that must not apply', () => {
    // The whole point of the class. `broadcast` drops a context equal by type + canonical JSON to
    // the retained one, which is right for "the current instrument" and wrong for "a click
    // happened": the repetition is the thing being observed.
    const bus = new LinkBusCore<FakePort>();
    const sink = new FakePort();
    bus.join(W1, 'sink', 'panel:i-src', sink);

    bus.event(W2, 'src', 'panel:i-src', ctx('r1'));
    bus.event(W2, 'src', 'panel:i-src', ctx('r1'));

    expect(sink.messages).toHaveLength(2);
  });

  it('is NOT replayed to a joiner — a fresh log must not open on a stale click', () => {
    // Retention's replay-on-join is correct for state and wrong here: linking a log to a panel
    // clicked ten minutes ago should show nothing until the next click.
    const bus = new LinkBusCore<FakePort>();
    const early = new FakePort();
    bus.join(W1, 'early', 'panel:i-src', early);
    bus.event(W2, 'src', 'panel:i-src', ctx('r1'));

    const late = new FakePort();
    bus.join(W1, 'late', 'panel:i-src', late);

    expect(late.messages).toEqual([]);
    // …and it left nothing behind that a `current()` reader could find.
    expect(bus.current('panel:i-src', 'chrome.panel.selection')).toBeUndefined();
  });

  it('creates NO channel when nobody is listening — the leak this class exists to avoid', () => {
    // `broadcast` ensures the channel, and the idle-drop needs BOTH members and retained context
    // empty, so a channel that has ever retained is never reclaimed. With a framework event on every
    // table selection that would be one permanent ChannelState per clicked panel, keyed by an
    // instance id re-minted on every reopen, in a worker that outlives every window.
    const bus = new LinkBusCore<FakePort>();
    bus.event(W2, 'src', 'panel:i-nobody', ctx('r1'));
    expect(bus.hasChannel('panel:i-nobody')).toBe(false);

    // The contrast, so this asserts the DIFFERENCE rather than that nothing ever creates a channel.
    bus.broadcast(W2, 'src', 'panel:i-nobody', { type: 'fdc3.instrument' }, 'c1');
    expect(bus.hasChannel('panel:i-nobody')).toBe(true);
  });

  it('excludes the origin panel and refuses the unlinked sentinel, exactly as broadcast does', () => {
    const bus = new LinkBusCore<FakePort>();
    const port = new FakePort();
    bus.join(W1, 'self', 'panel:i-self', port);

    // Origin exclusion is per (window, panel): the emitting panel does not hear itself.
    bus.event(W1, 'self', 'panel:i-self', ctx('r1'));
    // The port IS pushed and the message carries `origin`, so the WINDOW filters the emitting panel
    // out — the same split `broadcast` uses, rather than a second exclusion rule living here.
    expect(port.messages).toHaveLength(1);
    expect(port.messages[0]?.origin).toBe('self');
    // `originWindow` is load-bearing, not decoration: the window proxy treats its ABSENCE as "an old
    // worker" and falls back to excluding by panel id alone — which would wrongly suppress the event
    // at a same-id panel in another window, the #58 case the broadcast path exists to handle.
    expect(port.messages[0]?.originWindow).toBe(W1);

    bus.event(W2, 'src', CHANNEL_NONE, ctx('r1'));
    expect(bus.hasChannel(CHANNEL_NONE)).toBe(false);
  });
});
