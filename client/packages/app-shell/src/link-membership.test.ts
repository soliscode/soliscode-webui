import type { ConnectionClient } from '@soliscode/connection';
import type { PanelFramework } from './workspace-document.js';
import { describe, expect, it, vi } from 'vitest';

import { coalesceReconcile, createLinkMembership } from './link-membership.js';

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
    const framework = new Map<string, PanelFramework>();
    const membership = createLinkMembership(connection, framework);
    const changed = vi.fn();
    membership.subscribe(changed);

    membership.set('panel.prices', 'red');

    expect(join).toHaveBeenCalledWith('panel.prices', 'red');
    expect(framework.get('panel.prices')?.linkChannel).toBe('red');
    expect(membership.get('panel.prices')).toBe('red');
    expect(recordAction).toHaveBeenCalledWith(
      'panel.link',
      expect.objectContaining({ panelId: 'panel.prices', detail: { channel: 'red' } })
    );
    // No save callback here — the shell persists by observing this notification (slice-3 wiring).
    expect(changed).toHaveBeenCalledWith('panel.prices', 'red');
  });

  it('switching colours LEAVES the old channel first, or the panel ends up on both', () => {
    // `LinkBus.join` used to leave the prior channel for you. It stopped when membership became a
    // set (ADR-0031), because a panel may now follow several sources — so the palette's own
    // "switch" has to say the leave out loud. Forgetting it is not an error anywhere: the panel
    // simply keeps receiving from a colour the user moved it off, which reads as the framework
    // ignoring the picker.
    const { connection, join, leave } = fakeConnection();
    const framework = new Map<string, PanelFramework>();
    const membership = createLinkMembership(connection, framework);

    membership.set('panel.prices', 'red');
    expect(leave).not.toHaveBeenCalled(); // nothing to leave on the first join

    membership.set('panel.prices', 'blue');

    expect(leave).toHaveBeenCalledWith('panel.prices', 'red');
    expect(join).toHaveBeenLastCalledWith('panel.prices', 'blue');
    // Order matters only in that both happen; assert the pairing explicitly so a future refactor
    // cannot drop the leave and still satisfy "join was called with blue".
    expect(leave.mock.calls).toEqual([['panel.prices', 'red']]);
    expect(framework.get('panel.prices')?.linkChannel).toBe('blue');
  });

  it('re-picking the SAME colour does not leave and rejoin', () => {
    const { connection, leave } = fakeConnection();
    const framework = new Map<string, PanelFramework>();
    const membership = createLinkMembership(connection, framework);

    membership.set('panel.prices', 'red');
    membership.set('panel.prices', 'red');

    expect(leave).not.toHaveBeenCalled();
  });

  it('seed follows the same switch rule as set — one implementation, not two', () => {
    // `seed` is `set` minus the audit, and it lost the same implicit leave. Its stale-entry case is
    // unreachable today only because of another module's microtask scheduling, which is exactly the
    // kind of reachability this codebase has decided not to build on.
    const { connection, join, leave, recordAction } = fakeConnection();
    const framework = new Map<string, PanelFramework>([['panel.prices', { linkChannel: 'red' }]]);
    const membership = createLinkMembership(connection, framework);

    membership.seed('panel.prices', 'blue');

    expect(leave).toHaveBeenCalledWith('panel.prices', 'red');
    expect(join).toHaveBeenCalledWith('panel.prices', 'blue');
    expect(recordAction).not.toHaveBeenCalled(); // still audit-free: a default is not a user action
  });

  it('set(none) leaves the bus, clears the framework state, and audits unlink', () => {
    const { connection, leave, recordAction } = fakeConnection();
    const framework = new Map([['p', { linkChannel: 'red' }]]);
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
      ['open', { linkChannel: 'red' }],
      ['closed', { linkChannel: 'blue' }],
    ]);
    const membership = createLinkMembership(connection, framework);
    const cb = vi.fn();
    membership.subscribe(cb);

    membership.reconcile(new Set(['open']));

    expect(leave).toHaveBeenCalledWith('closed');
    expect(leave).not.toHaveBeenCalledWith('open');
    expect(framework.has('closed')).toBe(false);
    expect(framework.get('open')?.linkChannel).toBe('red');
    expect(cb).toHaveBeenCalledWith('closed', 'none'); // tab notified it's now unlinked
  });
});

describe('coalesceReconcile (within-window move guard, issue #58 item 1)', () => {
  it('a synchronous remove→add (an in-place move) keeps the panel’s channel; a real close forgets it', () => {
    const { connection, leave } = fakeConnection();
    const framework = new Map([['A', { linkChannel: 'red' }]]);
    const membership = createLinkMembership(connection, framework);

    // Drive the microtask flush deterministically — collect scheduled tasks instead of queueMicrotask.
    const tasks: (() => void)[] = [];
    let live = new Set(['A']);
    const schedule = coalesceReconcile(
      () => {
        membership.reconcile(live);
      },
      (task) => tasks.push(task)
    );

    // A move fires a synchronous remove→add: the live set momentarily loses 'A', then regains it. Both
    // fire the (coalesced) trigger; only ONE reconcile is queued, and it runs after the burst settles.
    live = new Set<string>(); // remove
    schedule();
    live = new Set(['A']); // re-add (same operation)
    schedule();
    expect(tasks).toHaveLength(1); // coalesced — not one reconcile per event

    tasks.splice(0).forEach((t) => {
      t();
    });
    expect(leave).not.toHaveBeenCalled(); // 'A' was live again by flush time — channel kept
    expect(framework.get('A')?.linkChannel).toBe('red');

    // A genuine close (panel stays absent through the flush) still forgets the channel, one tick later.
    live = new Set<string>();
    schedule();
    tasks.splice(0).forEach((t) => {
      t();
    });
    expect(leave).toHaveBeenCalledWith('A');
    expect(framework.has('A')).toBe(false);
  });

  it('defaults to queueMicrotask: reconcile runs once after the current synchronous burst', async () => {
    const { connection, leave } = fakeConnection();
    const membership = createLinkMembership(connection, new Map([['A', { linkChannel: 'red' }]]));
    let live = new Set(['A']);
    const schedule = coalesceReconcile(() => {
      membership.reconcile(live);
    });

    live = new Set<string>();
    schedule();
    live = new Set(['A']);
    schedule();
    expect(leave).not.toHaveBeenCalled(); // deferred — nothing ran synchronously

    await Promise.resolve(); // flush the microtask queue
    expect(leave).not.toHaveBeenCalled(); // 'A' live again by flush → kept
  });
});

describe('field-level framework mutations (ADR-0028, #146)', () => {
  it('unlinking clears only the channel, keeping panel settings', () => {
    // Before ADR-0028 an entry held only a channel, so unlink deleted the whole entry. With settings
    // living there too, that would have discarded a panel's overrides as a side effect of unlinking.
    const { connection } = fakeConnection();
    const framework = new Map<string, PanelFramework>([
      ['p', { linkChannel: 'red', settings: { 'x.y': 3 } }],
    ]);
    createLinkMembership(connection, framework).set('p', 'none');
    expect(framework.get('p')).toEqual({ settings: { 'x.y': 3 } });
  });

  it('unlinking a settings-free panel still removes the entry', () => {
    const { connection } = fakeConnection();
    const framework = new Map<string, PanelFramework>([['p', { linkChannel: 'red' }]]);
    createLinkMembership(connection, framework).set('p', 'none');
    expect(framework.has('p')).toBe(false);
  });

  it('linking preserves settings already on the entry', () => {
    const { connection } = fakeConnection();
    const framework = new Map<string, PanelFramework>([['p', { settings: { 'x.y': 3 } }]]);
    createLinkMembership(connection, framework).set('p', 'red');
    expect(framework.get('p')).toEqual({ settings: { 'x.y': 3 }, linkChannel: 'red' });
  });

  it('reconcile removes the WHOLE entry for a closed panel, settings included', () => {
    // The one case where deleting everything is right: the panel is gone, and ADR-0028 adopts that
    // pruning rather than letting a closed panel's overrides outlive it.
    const { connection } = fakeConnection();
    const framework = new Map<string, PanelFramework>([
      ['closed', { linkChannel: 'red', settings: { 'x.y': 3 } }],
      ['open', { settings: { 'x.y': 4 } }],
    ]);
    createLinkMembership(connection, framework).reconcile(new Set(['open']));
    expect(framework.has('closed')).toBe(false);
    expect(framework.get('open')).toEqual({ settings: { 'x.y': 4 } });
  });
});
