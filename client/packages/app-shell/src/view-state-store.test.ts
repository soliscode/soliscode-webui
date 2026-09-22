import { INITIAL_SUBSCRIPTION_STATE } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import { createViewStateRegistry, createViewStateStore } from './view-state-store.js';

describe('createViewStateStore (ADR-0035 §4)', () => {
  it('starts at the initial state and notifies on a change', () => {
    const store = createViewStateStore();
    expect(store.state()).toEqual(INITIAL_SUBSCRIPTION_STATE);

    const seen: string[] = [];
    store.subscribe(() => seen.push(store.state().health));
    store.set({
      health: 'error',
      incomplete: false,
      data: { kind: 'known', incomplete: false, pending: false },
    });

    expect(seen).toEqual(['error']);
  });

  it('does not notify when nothing moved', () => {
    const store = createViewStateStore();
    const seen: number[] = [];
    store.subscribe(() => seen.push(1));
    store.set({
      health: 'live',
      incomplete: true,
      data: { kind: 'known', incomplete: true, pending: false },
    });
    store.set({
      health: 'live',
      incomplete: true,
      data: { kind: 'known', incomplete: true, pending: false },
    });

    // The toolbar re-renders on this. A source that reports its health on a cadence, or two
    // subscriptions on one scope, would otherwise repaint chrome for a fact that did not change.
    expect(seen).toEqual([1]);
  });

  it('gives the same store to the mount and the toolbar', () => {
    const registry = createViewStateRegistry();
    expect(registry.storeFor('p/v')).toBe(registry.storeFor('p/v'));
    expect(registry.get('p/v')).toBe(registry.storeFor('p/v'));
    expect(registry.get('other/v')).toBeUndefined();
  });
});
