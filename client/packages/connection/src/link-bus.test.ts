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

    bus.broadcast(W1, 'A', inst('AAPL'), 'c1');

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

    bus.broadcast(W1, 'A', inst('AAPL'), 'c1');

    expect(red.messages).toHaveLength(1);
    expect(blue.messages).toHaveLength(0); // a blue panel never sees red's context
  });

  it('replays each retained type to a joining panel only (targeted), with empty origin fields', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.broadcast(W1, 'A', inst('AAPL'), 'c1');
    bus.broadcast(W1, 'A', { type: 'fdc3.timeRange', range: '1D' }, 'c2');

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
    bus.broadcast(W1, 'A', inst('AAPL'), 'c1');
    bus.broadcast(W1, 'A', { type: 'fdc3.timeRange', range: '1D' }, 'c2');

    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
    expect(bus.current('red', 'fdc3.timeRange')).toEqual({ type: 'fdc3.timeRange', range: '1D' });
  });

  it('de-dupes a context equal (by value, ignoring key order) to the retained one', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);

    bus.broadcast(W1, 'A', inst('AAPL', { name: 'Apple' }), 'c1');
    expect(b.messages).toHaveLength(1);

    // Same value, different key insertion order ⇒ de-duped (no new fan-out, no retain change).
    bus.broadcast(
      W1,
      'A',
      { id: { ticker: 'AAPL' }, name: 'Apple', type: 'fdc3.instrument' },
      'c2'
    );
    expect(b.messages).toHaveLength(1);

    // A genuine change ⇒ fans out.
    bus.broadcast(W1, 'A', inst('MSFT'), 'c3');
    expect(b.messages).toHaveLength(2);
  });

  it('an unlinked panel (channel none / never joined) emits nothing and receives nothing', () => {
    const bus = new LinkBusCore<FakePort>();
    const linked = new FakePort();
    const none = new FakePort();
    bus.join(W1, 'L', 'red', linked);
    bus.join(W1, 'N', CHANNEL_NONE, none); // a no-op leave: N is unlinked

    bus.broadcast(W1, 'N', inst('AAPL'), 'c1'); // unlinked → no-op
    expect(linked.messages).toHaveLength(0);
    expect(none.messages).toHaveLength(0);
    expect(bus.current('red', 'fdc3.instrument')).toBeUndefined();
  });

  it('leaving stops delivery; rejoining replays the retained context', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);
    bus.broadcast(W1, 'A', inst('AAPL'), 'c1');
    expect(b.messages).toHaveLength(1);

    bus.leave(W1, 'B');
    bus.broadcast(W1, 'A', inst('MSFT'), 'c2');
    expect(b.messages).toHaveLength(1); // B left → no more deliveries

    const b2 = new FakePort();
    bus.join(W1, 'B', 'red', b2);
    // Rejoin replays the latest retained instrument (MSFT) immediately.
    expect(b2.messages).toHaveLength(1);
    expect(b2.messages[0]?.context).toEqual(inst('MSFT'));
    expect(b2.messages[0]?.target).toBe('B');
  });

  it('switching channels clears membership in the old channel', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);
    bus.broadcast(W1, 'A', inst('AAPL'), 'c1');
    b.messages.length = 0;

    bus.join(W1, 'B', 'blue', b); // switch — leaves red, joins blue
    bus.broadcast(W1, 'A', inst('MSFT'), 'c2');
    expect(b.messages).toHaveLength(0); // B no longer on red
  });

  it('removePort leaves every panel hosted by a closed window port', () => {
    const bus = new LinkBusCore<FakePort>();
    const win = new FakePort(); // one window hosting two panels on red
    const other = new FakePort();
    bus.join(W1, 'P1', 'red', win);
    bus.join(W1, 'P2', 'red', win);
    bus.join(W2, 'Q', 'red', other);
    bus.broadcast(W2, 'Q', inst('AAPL'), 'c1');
    win.messages.length = 0;

    bus.removePort(win); // window closed
    bus.broadcast(W2, 'Q', inst('MSFT'), 'c2');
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

    bus.broadcast(W1, 'P', inst('AAPL'), 'c1');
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

    bus.broadcast(W2, 'P', inst('MSFT'), 'c2');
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

    bus.broadcast(W2, 'P', inst('MSFT'), 'c2');
    expect(w1.messages.filter((m) => m.target === undefined)).toHaveLength(0); // W1 reaped
    expect(w2.messages).toHaveLength(1); // W2 untouched
  });

  it('reports each channel member count on join + leave (the client.link.members distribution)', () => {
    const members: [string, number][] = [];
    const bus = new LinkBusCore<FakePort>((channel, count) => members.push([channel, count]));
    const a = new FakePort();
    const b = new FakePort();

    bus.join(W1, 'A', 'red', a);
    bus.join(W1, 'B', 'red', b);
    bus.join(W1, 'B', 'blue', b); // switch: leaves red (→1) then joins blue (→1)
    bus.leave(W1, 'A'); // red → 0

    expect(members).toEqual([
      ['red', 1],
      ['red', 2],
      ['red', 1],
      ['blue', 1],
      ['red', 0],
    ]);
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
          bus.broadcast(W1, self, msg.context, `${self}-echo`); // worst case: re-emit verbatim
        }
      };
    a.react = echo('A');
    b.react = echo('B');

    expect(() => {
      bus.broadcast(W1, 'A', inst('AAPL'), 'user');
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
          bus.broadcast(W1, self, inst(ticker), `${self}-norm`);
        }
      };
    a.react = reactNormalize('A');
    b.react = reactNormalize('B');

    expect(() => {
      bus.broadcast(W1, 'A', inst('aapl'), 'user');
    }).not.toThrow();
    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
  });
});
