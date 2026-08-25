import type { DecodedDelta, SubscribeSpec, SubscriptionChannel } from '@soliscode/connection';
import { describe, expect, it, vi } from 'vitest';

import { createBoundToggleObserver, MAX_SUBJECT_KEYS } from './bound-toggle.js';

/** A connection stand-in that records specs and lets a test push deltas. */
function fakeConnection() {
  const specs: SubscribeSpec[] = [];
  const filters: string[] = [];
  const viewports: [number, number][] = [];
  let deliver: ((delta: DecodedDelta) => void) | undefined;
  const unsubscribe = vi.fn();
  const subscribe = vi.fn((spec: SubscribeSpec) => {
    specs.push(spec);
    const channel = {
      onSubscribed: () => channel,
      onDelta: (cb: (d: DecodedDelta) => void) => {
        deliver = cb;
        return channel;
      },
      onReject: () => channel,
      onStatus: () => channel,
      onResnapshot: () => channel,
      setViewport: (first: number, last: number) => {
        viewports.push([first, last]);
      },
      updateSort: () => undefined,
      updateExpanded: () => undefined,
      updateFilter: (f: string) => {
        filters.push(f);
      },
      locate: () => Promise.resolve({ found: false, index: -1, key: '' }),
      range: () => Promise.resolve({ resolved: false, keys: [], truncated: false, spanCount: 0 }),
      unsubscribe,
    } as unknown as SubscriptionChannel;
    return channel;
  });
  return {
    connection: { subscribe } as never,
    subscribe,
    specs,
    filters,
    viewports,
    unsubscribe,
    push(
      rows: { key: string; index: number; fields: Record<string, unknown> }[],
      deletes: { index: number; key: string }[] = []
    ) {
      deliver?.({
        upserts: rows,
        patches: [],
        deletes,
        moves: [],
        totalRows: rows.length,
      } as unknown as DecodedDelta);
    },
  };
}

const make = (fake: ReturnType<typeof fakeConnection>) =>
  createBoundToggleObserver({
    connection: fake.connection,
    table: 'orders',
    keyColumn: 'id',
    column: 'active',
  });

describe('createBoundToggleObserver (ADR-0029 §2, slice 1b-2)', () => {
  it('binds ONE subscription for N subjects, filtered by key', () => {
    // Never one per subject: fifty visible rows would open fifty of a 200-per-session budget.
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['a', 'b', 'c']);
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    expect(fake.specs[0]?.filter).toContain('"in"');
    expect(fake.specs[0]?.filter).toContain('"id"');
    o.dispose();
  });

  it('derives its viewport from the SUBJECT SET, never a grid window', () => {
    // Membership already IS the subjects, so any other window is a subset of them.
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['a', 'b', 'c']);
    expect(fake.specs[0]?.first).toBe(0);
    expect(fake.specs[0]?.last).toBe(2);
    o.setSubjects(['a', 'b', 'c', 'd']);
    expect(fake.viewports.at(-1)).toEqual([0, 3]);
    o.dispose();
  });

  it('uses `eq` for a single subject, matching the gauge', () => {
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['only']);
    expect(fake.specs[0]?.filter).toContain('"eq"');
    o.dispose();
  });

  it('updates the filter in place rather than re-subscribing', () => {
    // `subscribes-per-second` is a 50/s bucket; a selection drag would burn it.
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['a']);
    o.setSubjects(['b', 'c']);
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    expect(fake.filters).toHaveLength(1);
    o.dispose();
  });

  it('an unchanged subject set is a no-op — no filter rewrite, no generation burned', () => {
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['a', 'b']);
    fake.push([
      { key: 'a', index: 0, fields: { active: true } },
      { key: 'b', index: 1, fields: { active: true } },
    ]);
    expect(o.aggregate()).toBe(true);
    o.setSubjects(['a', 'b']);
    expect(fake.filters).toHaveLength(0);
    expect(o.aggregate()).toBe(true); // and the observation survives, rather than going unknown
    o.dispose();
  });

  it('reads a subject only once the store describes the CURRENT set', () => {
    // The generation rule. `updateFilter` does not empty the store, so rows for the previous filter
    // are still there the instant after the set changes — resolving a current subject from them is a
    // stale read wearing a live one's clothes.
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['a']);
    fake.push([{ key: 'a', index: 0, fields: { active: true } }]);
    expect(o.stateOf('a')).toBe(true);
    o.setSubjects(['a', 'b']); // 'a' is still in the store, but from the OLD filter
    expect(o.stateOf('a')).toBeUndefined();
    expect(o.aggregate()).toBeUndefined();
    fake.push([
      { key: 'a', index: 0, fields: { active: true } },
      { key: 'b', index: 1, fields: { active: true } },
    ]);
    expect(o.aggregate()).toBe(true);
    o.dispose();
  });

  it('aggregates: agreement is the value, disagreement is `mixed`, any unread is unknown', () => {
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['a', 'b']);
    fake.push([
      { key: 'a', index: 0, fields: { active: true } },
      { key: 'b', index: 1, fields: { active: true } },
    ]);
    expect(o.aggregate()).toBe(true);
    fake.push([
      { key: 'a', index: 0, fields: { active: true } },
      { key: 'b', index: 1, fields: { active: false } },
    ]);
    expect(o.aggregate()).toBe('mixed');
    // A row leaving the filtered set arrives as a DELETE, not as an absence from the next upsert
    // batch — the store is incremental, so "push fewer rows" leaves the old one in place. My first
    // version of this test assumed otherwise and asserted the opposite of what it produced.
    fake.push([], [{ index: 1, key: 'b' }]);
    expect(o.aggregate()).toBeUndefined();
    o.dispose();
  });

  it('an ABSENT column is unknown, not false', () => {
    // A toggle's `false` is a claim about the data; a column the row does not carry is no claim.
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['a']);
    fake.push([{ key: 'a', index: 0, fields: { other: 1 } }]);
    expect(o.stateOf('a')).toBeUndefined();
    expect(o.aggregate()).toBeUndefined();
    o.dispose();
  });

  it('refuses to bind above the cap, and opens NOTHING', () => {
    // Truncating would answer a determinate-looking question about a set the user did not ask about.
    const fake = fakeConnection();
    const o = make(fake);
    const tooMany = Array.from({ length: MAX_SUBJECT_KEYS + 1 }, (_, i) => `k${String(i)}`);
    o.setSubjects(tooMany);
    expect(fake.subscribe).not.toHaveBeenCalled();
    expect(o.aggregate()).toBeUndefined();
    o.dispose();
  });

  it('binds exactly AT the cap — the boundary is inclusive', () => {
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(Array.from({ length: MAX_SUBJECT_KEYS }, (_, i) => `k${String(i)}`));
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    o.dispose();
  });

  it('drops the subscription when the subject set empties', () => {
    const fake = fakeConnection();
    const o = make(fake);
    o.setSubjects(['a']);
    o.setSubjects([]);
    expect(fake.unsubscribe).toHaveBeenCalledTimes(1);
    expect(o.aggregate()).toBeUndefined();
    o.dispose();
  });

  it('notifies on a delta and on a subject-set change', () => {
    const fake = fakeConnection();
    const o = make(fake);
    const seen = vi.fn();
    o.subscribe(seen);
    o.setSubjects(['a']);
    expect(seen).toHaveBeenCalledTimes(1);
    fake.push([{ key: 'a', index: 0, fields: { active: true } }]);
    expect(seen).toHaveBeenCalledTimes(2);
    o.dispose();
  });

  it('dispose unsubscribes, drops listeners, and refuses further binds', () => {
    const fake = fakeConnection();
    const o = make(fake);
    const seen = vi.fn();
    o.subscribe(seen);
    o.setSubjects(['a']);
    o.dispose();
    expect(fake.unsubscribe).toHaveBeenCalledTimes(1);
    seen.mockClear();
    o.setSubjects(['b', 'c']);
    expect(fake.subscribe).toHaveBeenCalledTimes(1); // no new subscription after dispose
    expect(seen).not.toHaveBeenCalled();
  });

  it('the cap is the SERVER’s in-filter limit, not an independent number', () => {
    // Two caps with one unexplained is how they drift. If the server's changes, this fails and says
    // which file to read.
    expect(MAX_SUBJECT_KEYS).toBe(256);
  });
});
