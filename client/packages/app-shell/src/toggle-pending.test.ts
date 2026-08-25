import { describe, expect, it, vi } from 'vitest';

import { TogglePendingStore, toggleKey } from './toggle-pending.js';

describe('TogglePendingStore (ADR-0029 §2)', () => {
  it('enters pending on a real change', () => {
    const store = new TogglePendingStore();
    expect(store.begin('k', true, false)).toBe(true);
    expect(store.isPending('k', false)).toBe(true);
  });

  it('does NOT enter pending for a no-op set, and tells the caller not to submit', () => {
    // The deadlock the design gate found: clearing on *change* would wait forever for a delta that
    // never comes, because the authoritative value already equals what was asked for.
    const store = new TogglePendingStore();
    expect(store.begin('k', true, true)).toBe(false);
    expect(store.isPending('k', true)).toBe(false);
  });

  it('stays pending until the observed value EQUALS the requested one', () => {
    const store = new TogglePendingStore();
    store.begin('k', true, false);
    expect(store.isPending('k', false)).toBe(true); // unchanged — still waiting
    expect(store.isPending('k', undefined)).toBe(true); // unreadable — still waiting
    expect(store.isPending('k', true)).toBe(false); // arrived
    expect(store.isPending('k', false)).toBe(false); // and settled: the entry is gone
  });

  it('isPending does NOT notify — it is read from render, and a notify there would loop', () => {
    const store = new TogglePendingStore();
    const seen = vi.fn();
    store.begin('k', true, false);
    store.subscribe(seen);
    expect(store.isPending('k', true)).toBe(false); // settles the entry
    expect(seen).not.toHaveBeenCalled();
  });

  it('a failure clears pending — there is no state coming to compare against', () => {
    const store = new TogglePendingStore();
    store.begin('k', true, false);
    store.fail('k');
    expect(store.isPending('k', false)).toBe(false);
  });

  it('notifies on every real transition, and only on those', () => {
    const store = new TogglePendingStore();
    const seen = vi.fn();
    store.subscribe(seen);
    store.begin('k', true, false);
    expect(seen).toHaveBeenCalledTimes(1);
    store.fail('k');
    expect(seen).toHaveBeenCalledTimes(2);
    store.fail('k'); // already cleared
    expect(seen).toHaveBeenCalledTimes(2);
  });

  it('keys the same action over two rows independently', () => {
    const store = new TogglePendingStore();
    const a = toggleKey('p/v', 'act', 'row1');
    const b = toggleKey('p/v', 'act', 'row2');
    expect(a).not.toBe(b);
    store.begin(a, true, false);
    expect(store.isPending(b, false)).toBe(false);
  });

  it('clearView drops a disposed view’s toggles and leaves others', () => {
    const store = new TogglePendingStore();
    store.begin(toggleKey('p/v1', 'act', 'r'), true, false);
    store.begin(toggleKey('p/v2', 'act', 'r'), true, false);
    store.clearView('p/v1');
    expect(store.isPending(toggleKey('p/v1', 'act', 'r'), false)).toBe(false);
    expect(store.isPending(toggleKey('p/v2', 'act', 'r'), false)).toBe(true);
  });

  it('clearView does not sweep a view whose key merely shares a prefix', () => {
    // `p/v1` must not take `p/v10` with it — the separator is part of the boundary.
    const store = new TogglePendingStore();
    store.begin(toggleKey('p/v10', 'act', 'r'), true, false);
    store.clearView('p/v1');
    expect(store.isPending(toggleKey('p/v10', 'act', 'r'), false)).toBe(true);
  });
});
