import type { NotificationSeverity } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import { createNotificationCenter, type Notification } from './notification-center.js';

function server(id: string, severity: NotificationSeverity = 'info'): Notification {
  return { id, severity, title: id, eventClass: 'e', ts: 0, actions: [], origin: 'server' };
}

function at(id: string, ts: number): Notification {
  return { ...server(id), ts };
}

describe('NotificationCenter', () => {
  it('ingests newest-first and dedupes by id (reporting acceptance)', () => {
    const center = createNotificationCenter();
    expect(center.ingest(server('a'))).toBe(true);
    expect(center.ingest(server('b'))).toBe(true);
    expect(center.ingest(server('a'))).toBe(false); // duplicate id rejected
    expect(center.list().map((n) => n.id)).toEqual(['b', 'a']);
  });

  it('evicts the oldest past capacity', () => {
    const center = createNotificationCenter({ capacity: 2 });
    center.ingest(server('a'));
    center.ingest(server('b'));
    center.ingest(server('c'));
    expect(center.list().map((n) => n.id)).toEqual(['c', 'b']); // 'a' evicted
  });

  it('backfill merges at its ts position instead of the head (#51)', () => {
    const center = createNotificationCenter();
    center.ingest(at('live-1', 100));
    center.ingest(at('live-2', 300));
    expect(center.ingestBackfill(at('healed', 200))).toBe(true);
    // Newest-first panel order preserved: the healed (older) item slots BETWEEN the live ones.
    expect(center.list().map((n) => n.id)).toEqual(['live-2', 'healed', 'live-1']);
    expect(center.list()[1]?.backfill).toBe(true);
    expect(center.list()[1]?.ack).toBeUndefined(); // never seen → still counts unacked
    expect(center.unackBySeverity().info).toBe(3);
  });

  it('backfill keeps arrival order among equal timestamps (#51)', () => {
    const center = createNotificationCenter();
    center.ingestBackfill(at('tie-1', 100));
    center.ingestBackfill(at('tie-2', 100));
    center.ingestBackfill(at('tie-3', 100)); // wire micros collapse to millis: ties are common
    expect(center.list().map((n) => n.id)).toEqual(['tie-1', 'tie-2', 'tie-3']);
  });

  it('backfill dedupes against live items and respects capacity (#51)', () => {
    const center = createNotificationCenter({ capacity: 2 });
    center.ingest(at('live', 300));
    expect(center.ingestBackfill(at('live', 300))).toBe(false); // heal overlaps live: no duplicate
    center.ingestBackfill(at('old-a', 100));
    center.ingestBackfill(at('old-b', 200)); // capacity 2: the OLDEST ('old-a') evicts
    expect(center.list().map((n) => n.id)).toEqual(['live', 'old-b']);
  });

  it('raise assigns a client id + origin + injected ts and returns the id', () => {
    const center = createNotificationCenter({ now: () => 100, idgen: () => 'client-fixed' });
    const id = center.raise({ severity: 'error', title: 'boom' });
    expect(id).toBe('client-fixed');
    expect(center.list()[0]).toMatchObject({
      id: 'client-fixed',
      origin: 'client',
      severity: 'error',
      title: 'boom',
      ts: 100,
    });
  });

  it('default-generated client ids are unique (collision-resistant)', () => {
    const center = createNotificationCenter();
    const a = center.raise({ severity: 'info', title: 'a' });
    const b = center.raise({ severity: 'info', title: 'b' });
    expect(a).not.toBe(b);
    expect(center.list()).toHaveLength(2);
  });

  it('keeps memory bounded when capacity is non-finite', () => {
    const center = createNotificationCenter({ capacity: Number.NaN });
    for (let i = 0; i < 600; i += 1) {
      center.ingest(server(`n-${String(i)}`));
    }
    expect(center.list()).toHaveLength(500); // NaN ⇒ default 500, eviction not disabled
  });

  it('replaces the object identity on ack (React-observable) without mutating the prior snapshot', () => {
    const center = createNotificationCenter({ now: () => 7 });
    center.ingest(server('a', 'error'));
    const before = center.list()[0];
    center.ack('a');
    const after = center.list()[0];
    expect(before?.ack).toBeUndefined(); // prior snapshot object untouched
    expect(after?.ack).toEqual({ by: 'user', ts: 7 });
    expect(after).not.toBe(before); // new identity
  });

  it('ack and ackAll set session-local ack and update unack counts', () => {
    const center = createNotificationCenter({ now: () => 5 });
    center.ingest(server('a', 'error'));
    center.ingest(server('b', 'warning'));
    center.ingest(server('c', 'error'));
    expect(center.unackBySeverity()).toMatchObject({ error: 2, warning: 1 });

    center.ack('a');
    expect(center.list().find((n) => n.id === 'a')?.ack).toEqual({ by: 'user', ts: 5 });
    expect(center.unackBySeverity().error).toBe(1);

    center.ackAll({ severity: 'error' });
    expect(center.unackBySeverity()).toMatchObject({ error: 0, warning: 1 }); // only errors acked

    center.ackAll();
    expect(center.unackBySeverity().warning).toBe(0);
  });

  it('notifies subscribers on real change and stops after unsubscribe', () => {
    const center = createNotificationCenter();
    let calls = 0;
    const off = center.onChange(() => {
      calls += 1;
    });
    center.ingest(server('a'));
    expect(calls).toBe(1);
    center.ingest(server('a')); // dedupe ⇒ no change ⇒ no notify
    expect(calls).toBe(1);
    off();
    center.ingest(server('b'));
    expect(calls).toBe(1);
  });
});
