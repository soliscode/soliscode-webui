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

describe('LinkBusCore', () => {
  it('fans a broadcast out to every member port, tagged with the origin panel', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join('A', 'red', a);
    bus.join('B', 'red', b);

    bus.broadcast('A', inst('AAPL'), 'c1');

    // Both members (including the origin's own port — it may host sibling panels; the window proxy
    // excludes the origin *panel*) receive one push carrying origin 'A' and no target.
    for (const port of [a, b]) {
      expect(port.messages).toHaveLength(1);
      const msg = port.messages[0];
      expect(msg?.origin).toBe('A');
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
    bus.join('A', 'red', red);
    bus.join('B', 'blue', blue);

    bus.broadcast('A', inst('AAPL'), 'c1');

    expect(red.messages).toHaveLength(1);
    expect(blue.messages).toHaveLength(0); // a blue panel never sees red's context
  });

  it('replays each retained type to a joining panel only (targeted)', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    bus.join('A', 'red', a);
    bus.broadcast('A', inst('AAPL'), 'c1');
    bus.broadcast('A', { type: 'fdc3.timeRange', range: '1D' }, 'c2');

    const late = new FakePort();
    bus.join('LATE', 'red', late);

    // The joiner immediately gets both retained types as targeted replays — and nothing leaks to A.
    expect(late.messages).toHaveLength(2);
    for (const msg of late.messages) {
      expect(msg.target).toBe('LATE');
      expect(msg.origin).toBe('');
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
    bus.join('A', 'red', new FakePort());
    bus.broadcast('A', inst('AAPL'), 'c1');
    bus.broadcast('A', { type: 'fdc3.timeRange', range: '1D' }, 'c2');

    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
    expect(bus.current('red', 'fdc3.timeRange')).toEqual({ type: 'fdc3.timeRange', range: '1D' });
  });

  it('de-dupes a context equal (by value, ignoring key order) to the retained one', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join('A', 'red', a);
    bus.join('B', 'red', b);

    bus.broadcast('A', inst('AAPL', { name: 'Apple' }), 'c1');
    expect(b.messages).toHaveLength(1);

    // Same value, different key insertion order ⇒ de-duped (no new fan-out, no retain change).
    bus.broadcast('A', { id: { ticker: 'AAPL' }, name: 'Apple', type: 'fdc3.instrument' }, 'c2');
    expect(b.messages).toHaveLength(1);

    // A genuine change ⇒ fans out.
    bus.broadcast('A', inst('MSFT'), 'c3');
    expect(b.messages).toHaveLength(2);
  });

  it('an unlinked panel (channel none / never joined) emits nothing and receives nothing', () => {
    const bus = new LinkBusCore<FakePort>();
    const linked = new FakePort();
    const none = new FakePort();
    bus.join('L', 'red', linked);
    bus.join('N', CHANNEL_NONE, none); // a no-op leave: N is unlinked

    bus.broadcast('N', inst('AAPL'), 'c1'); // unlinked → no-op
    expect(linked.messages).toHaveLength(0);
    expect(none.messages).toHaveLength(0);
    expect(bus.current('red', 'fdc3.instrument')).toBeUndefined();
  });

  it('leaving stops delivery; rejoining replays the retained context', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join('A', 'red', a);
    bus.join('B', 'red', b);
    bus.broadcast('A', inst('AAPL'), 'c1');
    expect(b.messages).toHaveLength(1);

    bus.leave('B');
    bus.broadcast('A', inst('MSFT'), 'c2');
    expect(b.messages).toHaveLength(1); // B left → no more deliveries

    const b2 = new FakePort();
    bus.join('B', 'red', b2);
    // Rejoin replays the latest retained instrument (MSFT) immediately.
    expect(b2.messages).toHaveLength(1);
    expect(b2.messages[0]?.context).toEqual(inst('MSFT'));
    expect(b2.messages[0]?.target).toBe('B');
  });

  it('switching channels clears membership in the old channel', () => {
    const bus = new LinkBusCore<FakePort>();
    const a = new FakePort();
    const b = new FakePort();
    bus.join('A', 'red', a);
    bus.join('B', 'red', b);
    bus.broadcast('A', inst('AAPL'), 'c1');
    b.messages.length = 0;

    bus.join('B', 'blue', b); // switch — leaves red, joins blue
    bus.broadcast('A', inst('MSFT'), 'c2');
    expect(b.messages).toHaveLength(0); // B no longer on red
  });

  it('removePort leaves every panel hosted by a closed window port', () => {
    const bus = new LinkBusCore<FakePort>();
    const win = new FakePort(); // one window hosting two panels on red
    const other = new FakePort();
    bus.join('P1', 'red', win);
    bus.join('P2', 'red', win);
    bus.join('Q', 'red', other);
    bus.broadcast('Q', inst('AAPL'), 'c1');
    win.messages.length = 0;

    bus.removePort(win); // window closed
    bus.broadcast('Q', inst('MSFT'), 'c2');
    expect(win.messages).toHaveLength(0); // both P1 and P2 are gone
  });

  it('reports each channel member count on join + leave (the client.link.members gauge)', () => {
    const members: [string, number][] = [];
    const bus = new LinkBusCore<FakePort>((channel, count) => members.push([channel, count]));
    const a = new FakePort();
    const b = new FakePort();

    bus.join('A', 'red', a);
    bus.join('B', 'red', b);
    bus.join('B', 'blue', b); // switch: leaves red (→1) then joins blue (→1)
    bus.leave('A'); // red → 0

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
    bus.join('A', 'red', a);
    bus.join('B', 'red', b);

    let posts = 0;
    const cap = 50;
    const echo =
      (self: string) =>
      (msg: LinkContextMessage): void => {
        if (++posts > cap) {
          throw new Error('link bus failed to converge (ping-pong)');
        }
        if (msg.origin !== self && msg.target === undefined) {
          bus.broadcast(self, msg.context, `${self}-echo`); // worst case: re-emit verbatim
        }
      };
    a.react = echo('A');
    b.react = echo('B');

    expect(() => {
      bus.broadcast('A', inst('AAPL'), 'user');
    }).not.toThrow();
    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
  });

  it('converges in a bounded hop count when a reaction normalizes the context', () => {
    const bus = new LinkBusCore<ReactivePort>();
    const a = new ReactivePort();
    const b = new ReactivePort();
    bus.join('A', 'red', a);
    bus.join('B', 'red', b);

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
          bus.broadcast(self, inst(ticker), `${self}-norm`);
        }
      };
    a.react = reactNormalize('A');
    b.react = reactNormalize('B');

    expect(() => {
      bus.broadcast('A', inst('aapl'), 'user');
    }).not.toThrow();
    expect(bus.current('red', 'fdc3.instrument')).toEqual(inst('AAPL'));
  });
});
