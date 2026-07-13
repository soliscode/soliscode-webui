import type { NotificationSeverity } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import { createNotificationCenter, type Notification } from './notification-center.js';
import { createNotificationRowSource } from './notification-row-source.js';

function server(id: string, severity: NotificationSeverity, ts: number): Notification {
  return { id, severity, title: `T-${id}`, eventClass: 'evt', ts, actions: [], origin: 'server' };
}

describe('notification row source', () => {
  it('projects the store newest-first into grid rows with sequential indices', () => {
    const center = createNotificationCenter();
    const source = createNotificationRowSource(center);
    center.ingest(server('a', 'info', 0)); // 1970-01-01T00:00:00Z
    center.ingest(server('b', 'error', 3_600_000)); // 01:00:00Z

    const rows = source.rows();
    expect(rows.map((r) => r.key)).toEqual(['b', 'a']); // newest first
    expect(rows.map((r) => r.index)).toEqual([0, 1]); // sequential
    expect(rows[0]?.fields).toMatchObject({
      severity: 'error',
      title: 'T-b',
      eventClass: 'evt',
      ts: '01:00:00',
    });
    expect(source.total()).toBe(2);
  });

  it('filters by severity and renders the ack column', () => {
    const center = createNotificationCenter({ now: () => 5 });
    const source = createNotificationRowSource(center);
    center.ingest(server('a', 'error', 0));
    center.ingest(server('b', 'warning', 0));
    center.ingest(server('c', 'error', 0));

    source.setSeverityFilter('error');
    expect(source.rows().map((r) => r.key)).toEqual(['c', 'a']);
    expect(source.total()).toBe(2);

    center.ack('a');
    expect(source.rows().find((r) => r.key === 'a')?.fields['ack']).toBe('✓');
    expect(source.rows().find((r) => r.key === 'c')?.fields['ack']).toBe('');

    source.setSeverityFilter(undefined);
    expect(source.total()).toBe(3);
  });

  it('notifies on store changes and on filter changes, and stops after dispose', () => {
    const center = createNotificationCenter();
    const source = createNotificationRowSource(center);
    let calls = 0;
    const off = source.onChange(() => {
      calls += 1;
    });
    center.ingest(server('a', 'info', 0)); // store change
    expect(calls).toBe(1);
    source.setSeverityFilter('info'); // filter change ⇒ re-render
    expect(calls).toBe(2);
    off();
    source.setSeverityFilter(undefined);
    expect(calls).toBe(2);

    source.dispose();
    center.ingest(server('b', 'info', 0)); // no subscribers left
    expect(calls).toBe(2);
  });
});
