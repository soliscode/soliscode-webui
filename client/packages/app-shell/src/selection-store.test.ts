import type { GridSelectionSnapshot } from '@soliscode/components';
import { describe, expect, it, vi } from 'vitest';

import { createSelectionStore, createViewSelectionRegistry } from './selection-store.js';

const gridSnap = (over: Partial<GridSelectionSnapshot> = {}): GridSelectionSnapshot => ({
  keys: ['k1', 'k2'],
  rows: [
    { index: 0, key: 'k1', fields: { qty: 5, symbol: 'AAPL' } },
    { index: 1, key: 'k2', fields: { qty: 2, symbol: 'MSFT' } },
  ],
  ...over,
});

describe('createSelectionStore', () => {
  it('starts empty', () => {
    expect(createSelectionStore().snapshot()).toEqual({ count: 0, keys: [], rows: [] });
  });

  it('converts a grid snapshot: count = keys.length, rows = fields + reserved key', () => {
    const store = createSelectionStore();
    store.set(gridSnap());
    expect(store.snapshot()).toEqual({
      count: 2,
      keys: ['k1', 'k2'],
      rows: [
        { qty: 5, symbol: 'AAPL', key: 'k1' },
        { qty: 2, symbol: 'MSFT', key: 'k2' },
      ],
    });
  });

  it('counts every selected key even when some rows are unresolved (off-window)', () => {
    const store = createSelectionStore();
    store.set(gridSnap({ keys: ['k1', 'k2', 'k3'], rows: [{ index: 0, key: 'k1', fields: {} }] }));
    expect(store.snapshot().count).toBe(3); // 3 selected, only 1 row resolved
    expect(store.snapshot().rows).toHaveLength(1);
  });

  it('notifies subscribers on set and stops after unsubscribe', () => {
    const store = createSelectionStore();
    const listener = vi.fn();
    const off = store.subscribe(listener);
    store.set(gridSnap());
    expect(listener).toHaveBeenCalledTimes(1);
    off();
    store.set(gridSnap({ keys: ['k1'] }));
    expect(listener).toHaveBeenCalledTimes(1);
  });
});

describe('createViewSelectionRegistry', () => {
  it('gets-or-creates one store per viewKey (stable instance)', () => {
    const reg = createViewSelectionRegistry();
    const a = reg.storeFor('panel.x/grid');
    expect(reg.storeFor('panel.x/grid')).toBe(a); // same instance on re-request
    expect(reg.storeFor('panel.x/other')).not.toBe(a); // different view → different store
  });

  it('get() returns undefined for an unseen view, the store once created', () => {
    const reg = createViewSelectionRegistry();
    expect(reg.get('panel.x/grid')).toBeUndefined();
    const store = reg.storeFor('panel.x/grid');
    expect(reg.get('panel.x/grid')).toBe(store);
  });
});
