import type { ConnectionClient } from '@soliscode/connection';
import { describe, expect, it, vi } from 'vitest';

import { createLinkMembership } from './link-membership.js';

function fakeConnection() {
  const join = vi.fn();
  const leave = vi.fn();
  const recordAction = vi.fn();
  const connection = {
    linkBus: { join, leave, broadcast: vi.fn(), onContext: () => () => undefined },
    recordAction,
  } as unknown as ConnectionClient;
  return { connection, join, leave, recordAction };
}

describe('createLinkMembership', () => {
  it('set(channel) joins the bus, records framework state, audits link, and notifies subscribers', () => {
    const { connection, join, recordAction } = fakeConnection();
    const framework = new Map<string, string>();
    const membership = createLinkMembership(connection, framework);
    const changed = vi.fn();
    membership.subscribe(changed);

    membership.set('panel.prices', 'red');

    expect(join).toHaveBeenCalledWith('panel.prices', 'red');
    expect(framework.get('panel.prices')).toBe('red');
    expect(membership.get('panel.prices')).toBe('red');
    expect(recordAction).toHaveBeenCalledWith(
      'panel.link',
      expect.objectContaining({ panelId: 'panel.prices', detail: { channel: 'red' } })
    );
    // No save callback here — the shell persists by observing this notification (slice-3 wiring).
    expect(changed).toHaveBeenCalledWith('panel.prices', 'red');
  });

  it('set(none) leaves the bus, clears the framework state, and audits unlink', () => {
    const { connection, leave, recordAction } = fakeConnection();
    const framework = new Map([['p', 'red']]);
    const membership = createLinkMembership(connection, framework);

    membership.set('p', 'none');

    expect(leave).toHaveBeenCalledWith('p');
    expect(framework.has('p')).toBe(false);
    expect(membership.get('p')).toBe('none');
    expect(recordAction).toHaveBeenCalledWith('panel.unlink', expect.anything());
  });

  it('get returns none for an unlinked panel', () => {
    const { connection } = fakeConnection();
    expect(createLinkMembership(connection, new Map()).get('x')).toBe('none');
  });

  it('notifies subscribers on set; unsubscribe stops it', () => {
    const { connection } = fakeConnection();
    const membership = createLinkMembership(connection, new Map());
    const cb = vi.fn();
    const off = membership.subscribe(cb);

    membership.set('p', 'blue');
    expect(cb).toHaveBeenCalledWith('p', 'blue');

    off();
    membership.set('p', 'green');
    expect(cb).toHaveBeenCalledTimes(1); // no further delivery after unsubscribe
  });

  it('reconcile leaves + forgets panels that are no longer live, keeps the rest', () => {
    const { connection, leave } = fakeConnection();
    const framework = new Map([
      ['open', 'red'],
      ['closed', 'blue'],
    ]);
    const membership = createLinkMembership(connection, framework);
    const cb = vi.fn();
    membership.subscribe(cb);

    membership.reconcile(new Set(['open']));

    expect(leave).toHaveBeenCalledWith('closed');
    expect(leave).not.toHaveBeenCalledWith('open');
    expect(framework.has('closed')).toBe(false);
    expect(framework.get('open')).toBe('red');
    expect(cb).toHaveBeenCalledWith('closed', 'none'); // tab notified it's now unlinked
  });
});
