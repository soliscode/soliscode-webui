import { describe, expect, it } from 'vitest';

import { createPortalRegistry } from './portal-registry.js';

const host = (): HTMLElement => document.createElement('div');
const node = (label: string): string => label; // a ReactNode stand-in; the registry never renders it

describe('createPortalRegistry', () => {
  it('registers, updates in place, and unregisters a portal, notifying subscribers', () => {
    const reg = createPortalRegistry();
    let ticks = 0;
    reg.subscribe(() => (ticks += 1));
    const h = host();

    const portal = reg.mountPortal('p/form', h);
    portal.render(node('a'));
    expect(reg.getSnapshot().get('p/form')).toMatchObject({ host: h, node: 'a' });

    // Re-render (O8 readopt) reuses the same key + host; snapshot ref changes (immutable) so subscribers fire.
    const before = reg.getSnapshot();
    portal.render(node('b'));
    expect(reg.getSnapshot().get('p/form')?.node).toBe('b');
    expect(reg.getSnapshot()).not.toBe(before);

    portal.dispose();
    expect(reg.getSnapshot().has('p/form')).toBe(false);
    expect(ticks).toBe(3); // render, re-render, dispose
  });

  it('a stale dispose does NOT remove a newer remount of the same viewKey (close→reopen race)', () => {
    const reg = createPortalRegistry();

    // Old registration for a panel that is closing.
    const oldPortal = reg.mountPortal('p/form', host());
    oldPortal.render(node('old'));
    const oldToken = reg.getSnapshot().get('p/form')?.token;

    // The panel reopens (same viewKey) BEFORE the old close's disposer runs.
    const newHost = host();
    const newPortal = reg.mountPortal('p/form', newHost);
    newPortal.render(node('new'));
    expect(reg.getSnapshot().get('p/form')).toMatchObject({ host: newHost, node: 'new' });
    // The remount carries a NEW token: the shell keys each portal's error boundary by it, so a panel that
    // failed and was reopened starts with a fresh boundary rather than the old latched error (#273).
    const newToken = reg.getSnapshot().get('p/form')?.token;
    expect(newToken).not.toBe(oldToken);

    // Now the stale disposer runs — it must be a no-op (it no longer owns the key).
    oldPortal.dispose();
    expect(reg.getSnapshot().get('p/form')).toMatchObject({
      host: newHost,
      node: 'new',
      token: newToken,
    });

    // The newer registration still disposes itself correctly.
    newPortal.dispose();
    expect(reg.getSnapshot().has('p/form')).toBe(false);
  });

  it('subscribe returns an unsubscribe that stops notifications', () => {
    const reg = createPortalRegistry();
    let ticks = 0;
    const off = reg.subscribe(() => (ticks += 1));
    reg.mountPortal('k', host()).render(node('x'));
    expect(ticks).toBe(1);
    off();
    reg.mountPortal('k2', host()).render(node('y'));
    expect(ticks).toBe(1);
  });
});
