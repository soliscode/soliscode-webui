/**
 * A panel's link identity (ADR-0031). The interesting cases are all about NOT minting: an identity
 * that changes when it should not is indistinguishable from a working one until something follows
 * the panel, at which point the link is silently gone.
 */
import { describe, expect, it } from 'vitest';

import {
  ensureInstanceId,
  ensureInstanceIds,
  isLinkablePanel,
  mintInstanceId,
} from './panel-instance.js';

interface Entry {
  instanceId?: string;
  linkChannel?: string;
  settings?: Record<string, unknown>;
}

describe('panel instance identity', () => {
  it('mints for a panel that has none, and leaves an existing id alone', () => {
    const framework = new Map<string, Entry>();

    expect(ensureInstanceId(framework, 'panel.prices')).toBe(true);
    const minted = framework.get('panel.prices')?.instanceId;
    expect(minted).toBeDefined();

    // The reload case: `reloadPanel` is closePanel + openWith on the SAME id, so the open path runs
    // again for a panel that already exists. A mint here would hand it a new identity on every O8
    // reload badge and orphan everything following it — the reason this is mint-IF-ABSENT and not
    // mint-on-open.
    expect(ensureInstanceId(framework, 'panel.prices')).toBe(false);
    expect(framework.get('panel.prices')?.instanceId).toBe(minted);
  });

  it('preserves the entry it is minting into', () => {
    // The entry is shared with panel settings and link membership (ADR-0028), and every mutation on
    // it is field-level for that reason: minting must not be the one write that drops a user's
    // panel-scope overrides.
    const framework = new Map<string, Entry>([
      ['panel.prices', { settings: { 'grid.density': 'compact' }, linkChannel: 'red' }],
    ]);

    ensureInstanceId(framework, 'panel.prices');

    const entry = framework.get('panel.prices');
    expect(entry?.instanceId).toMatch(/^i-/);
    expect(entry?.settings).toEqual({ 'grid.density': 'compact' });
    expect(entry?.linkChannel).toBe('red');
  });

  it('gives the builtin notifications panel no identity', () => {
    // It has no `linking` metadata to emit or consume with, so an id would be framework state it can
    // never use — the same exclusion it already has from panel settings.
    const framework = new Map<string, Entry>();

    expect(ensureInstanceId(framework, 'panel.sc-notifications')).toBe(false);
    expect(framework.has('panel.sc-notifications')).toBe(false);
    expect(isLinkablePanel('panel.sc-notifications')).toBe(false);
    expect(isLinkablePanel('panel.prices')).toBe(true);
  });

  it('mints unique ids', () => {
    const ids = new Set(Array.from({ length: 200 }, () => mintInstanceId()));
    expect(ids.size).toBe(200);
  });

  describe('ensureInstanceIds (the restore path)', () => {
    it('mints for live panels that have NO framework entry at all', () => {
      // The whole reason restore enumerates panels rather than entries: in a document written before
      // ADR-0031 a panel with neither a channel nor settings has no entry, which is most panels.
      // Driving the mint off `framework` would mint nothing and leave every restored panel
      // identity-less — invisible until a control asks for an id that was never created.
      const framework = new Map<string, Entry>([['panel.blotter', { linkChannel: 'red' }]]);

      expect(ensureInstanceIds(framework, ['panel.prices', 'panel.blotter'])).toBe(true);

      expect(framework.get('panel.prices')?.instanceId).toBeDefined();
      expect(framework.get('panel.blotter')?.instanceId).toBeDefined();
      expect(framework.get('panel.blotter')?.linkChannel).toBe('red');
    });

    it('reports nothing minted when every live panel already has one, so restore does not save', () => {
      // The return value is what decides whether restore flushes a save. Reporting `true` here would
      // make every restore write the workspace back for no change.
      const framework = new Map<string, Entry>([
        ['panel.prices', { instanceId: 'i-1' }],
        ['panel.blotter', { instanceId: 'i-2' }],
      ]);

      expect(ensureInstanceIds(framework, ['panel.prices', 'panel.blotter'])).toBe(false);
    });

    it('does not resurrect an entry for a panel that is no longer live', () => {
      // It mints for the LIVE set; a stale entry is `reconcile`'s business, not this function's.
      const framework = new Map<string, Entry>([['panel.gone', { instanceId: 'i-old' }]]);

      ensureInstanceIds(framework, ['panel.prices']);

      expect(framework.get('panel.gone')?.instanceId).toBe('i-old');
      expect(framework.get('panel.prices')?.instanceId).toBeDefined();
    });
  });
});
