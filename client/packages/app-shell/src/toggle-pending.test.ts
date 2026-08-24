import { describe, expect, it, vi } from 'vitest';

import { TogglePendingStore, toggleKey } from './toggle-pending.js';

describe('TogglePendingStore (ADR-0029 §2)', () => {
  it('enters pending and reports the requested value', () => {
    const store = new TogglePendingStore();
    expect(store.begin('k', true, false)).toBe(true);
    expect(store.requested('k')).toBe(true);
  });

  it('does NOT enter pending for a no-op set, and tells the caller not to submit', () => {
    // The deadlock the design gate found: clearing on *change* would wait forever for a delta that
    // never comes, because the authoritative value already equals what was asked for.
    const store = new TogglePendingStore();
    expect(store.begin('k', true, true)).toBe(false);
    expect(store.requested('k')).toBeUndefined();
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

  it('a failure clears pending — there is no state to compare against', () => {
    const store = new TogglePendingStore();
    store.begin('k', true, false);
    store.fail('k');
    expect(store.requested('k')).toBeUndefined();
  });

  it('notifies on every transition, and only on real ones', () => {
    const store = new TogglePendingStore();
    const seen = vi.fn();
    store.subscribe(seen);
    store.begin('k', true, false);
    expect(seen).toHaveBeenCalledTimes(1);
    store.fail('k');
    expect(seen).toHaveBeenCalledTimes(2);
    store.fail('k'); // already cleared — no notify
    expect(seen).toHaveBeenCalledTimes(2);
  });

  it('keys the same action over two rows independently', () => {
    const store = new TogglePendingStore();
    const a = toggleKey('act', 'p/v', 'row1');
    const b = toggleKey('act', 'p/v', 'row2');
    expect(a).not.toBe(b);
    store.begin(a, true, false);
    expect(store.requested(b)).toBeUndefined();
  });

  it('a row-less (view-scope) key is distinct from a row key of the same action', () => {
    expect(toggleKey('act', 'p/v')).not.toBe(toggleKey('act', 'p/v', 'row1'));
  });

  it('clearPrefix drops a disposed view’s pending toggles and leaves others', () => {
    // A pending toggle must not outlive its view: the delta that would clear it is gone with the
    // subscription, so it would sit disabled forever if the panel were reopened.
    const store = new TogglePendingStore();
    store.begin(toggleKey('act', 'p/v1', 'r'), true, false);
    store.begin(toggleKey('act', 'p/v2', 'r'), true, false);
    store.clearPrefix('p/v1');
    expect(store.requested(toggleKey('act', 'p/v1', 'r'))).toBeUndefined();
    expect(store.requested(toggleKey('act', 'p/v2', 'r'))).toBe(true);
  });

  it('clearPrefix does not match a view key that merely shares a prefix', () => {
    // `p/v1` must not sweep `p/v10` — the separator is part of the boundary.
    const store = new TogglePendingStore();
    store.begin(toggleKey('act', 'p/v10', 'r'), true, false);
    store.clearPrefix('p/v1');
    expect(store.requested(toggleKey('act', 'p/v10', 'r'))).toBe(true);
  });
});
