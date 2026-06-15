import { describe, expect, it } from 'vitest';

import { PanelStore } from './panel-store.js';
import type { DecodedDelta, DecodedRow } from './status.js';

function delta(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}

function row(
  index: number,
  key: string,
  fields: Record<string, string | number | boolean> = {}
): DecodedRow {
  return { index, key, fields };
}

/** A controllable rAF: callbacks queue until `run()` drains them. */
function fakeRaf(): { raf: (cb: () => void) => void; run: () => void } {
  const queue: Array<() => void> = [];
  return {
    raf: (cb) => {
      queue.push(cb);
    },
    run: () => {
      queue.splice(0).forEach((cb) => {
        cb();
      });
    },
  };
}

describe('PanelStore', () => {
  it('coalesces a burst of deltas onto one frame and orders rows by index', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    let notifications = 0;
    store.onChange(() => {
      notifications += 1;
    });

    store.applyDelta(
      delta({ upserts: [row(1, 'b', { p: '2' }), row(0, 'a', { p: '1' })], totalRows: 2 })
    );
    store.applyDelta(delta({ patches: [row(0, 'a', { p: '9' })], totalRows: 2 }));
    expect(store.rows()).toEqual([]); // nothing applied before the frame runs

    run();
    expect(notifications).toBe(1); // both deltas coalesced into one render
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'b']);
    expect(store.rows()[0]?.fields.p).toBe('9');
    expect(store.total()).toBe(2);
  });

  it('applies deletes and moves', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applySnapshot([row(0, 'a'), row(1, 'b'), row(2, 'c')], 3);
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'b', 'c']);

    store.applyDelta(
      delta({
        deletes: [{ index: 1, key: 'b' }],
        moves: [{ fromIndex: 2, toIndex: 1, key: 'c' }],
        totalRows: 2,
      })
    );
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'c']);
    expect(store.size()).toBe(2);
    expect(store.total()).toBe(2);
  });

  it('treats a patch for an unknown key as an insert', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applyDelta(delta({ patches: [row(0, 'z', { p: '5' })], totalRows: 1 }));
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['z']);
    expect(store.rows()[0]?.fields.p).toBe('5');
  });

  it('flush is a no-op with nothing pending and onChange can be removed', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    let notifications = 0;
    const off = store.onChange(() => {
      notifications += 1;
    });
    store.flush(); // nothing pending
    expect(notifications).toBe(0);

    off();
    store.applyDelta(delta({ upserts: [row(0, 'a')], totalRows: 1 }));
    run();
    expect(notifications).toBe(0); // listener removed
    expect(store.size()).toBe(1);
  });
});
