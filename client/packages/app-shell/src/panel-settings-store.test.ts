/**
 * The panel-scope store arm (ADR-0028, #146) — the half that decides where a panel override lives.
 */
import { describe, expect, it, vi } from 'vitest';

import { panelScopedValues, panelSignature, withPanelScope } from './panel-settings-store.js';
import type { ScopedValue } from '@soliscode/settings';

import type { PanelFramework } from './workspace-document.js';

const delegate = () => ({
  load: vi.fn<() => Promise<ScopedValue[]>>(() => Promise.resolve([])),
  save: vi.fn(() => Promise.resolve()),
  remove: vi.fn(() => Promise.resolve()),
});

const backend = (framework: Map<string, PanelFramework> = new Map()) => ({ framework });

describe('withPanelScope', () => {
  it('routes global and app writes to the delegate, untouched', async () => {
    const d = delegate();
    const b = backend();
    const store = withPanelScope(d, b);
    await store.save({ scope: 'global', key: '', id: 'a', value: 1 });
    await store.save({ scope: 'app', key: 'demo', id: 'b', value: 2 });
    expect(d.save).toHaveBeenCalledTimes(2);
    expect(b.framework.size).toBe(0); // nothing routed into the workspace
  });

  it('writes a panel value into the framework map, and only mutates', async () => {
    // Scheduling the workspace save is the HOST's job, from a settings subscription — this store
    // knows nothing about React, so it cannot hold a ref or a state value to call.
    const d = delegate();
    const b = backend();
    await withPanelScope(d, b).save({ scope: 'panel', key: 'panel.a', id: 'x.y', value: 3 });
    expect(d.save).not.toHaveBeenCalled();
    expect(b.framework.get('panel.a')).toEqual({ settings: { 'x.y': 3 } });
  });

  it('preserves the link channel when writing a setting', async () => {
    const b = backend(new Map([['panel.a', { linkChannel: 'red' }]]));
    await withPanelScope(delegate(), b).save({
      scope: 'panel',
      key: 'panel.a',
      id: 'x.y',
      value: 3,
    });
    expect(b.framework.get('panel.a')).toEqual({ linkChannel: 'red', settings: { 'x.y': 3 } });
  });

  it('removes ONE id, never the entry — a reset must not unlink the panel', async () => {
    const b = backend(
      new Map([['panel.a', { linkChannel: 'red', settings: { 'x.y': 3, 'z.w': 4 } }]])
    );
    await withPanelScope(delegate(), b).remove('panel', 'panel.a', 'x.y');
    expect(b.framework.get('panel.a')).toEqual({ linkChannel: 'red', settings: { 'z.w': 4 } });
  });

  it('clears the settings map when its last id is removed, keeping the channel', async () => {
    const b = backend(new Map([['panel.a', { linkChannel: 'red', settings: { 'x.y': 3 } }]]));
    await withPanelScope(delegate(), b).remove('panel', 'panel.a', 'x.y');
    expect(b.framework.get('panel.a')?.linkChannel).toBe('red');
    expect(b.framework.get('panel.a')?.settings).toBeUndefined();
  });

  it('load() returns only the delegate values — panel values arrive by hydration', async () => {
    // The workspace fragment does not exist when the service loads, and load() applies once. Panel
    // values are handed over separately through applyExternal when the fragment restores.
    const d = delegate();
    d.load.mockResolvedValue([{ scope: 'global' as const, key: '', id: 'a', value: 1 }]);
    const b = backend(new Map([['panel.a', { settings: { 'x.y': 3 } }]]));
    expect(await withPanelScope(d, b).load()).toEqual([
      { scope: 'global', key: '', id: 'a', value: 1 },
    ]);
  });

  it('does not fan panel writes across windows', () => {
    // Panel state is per-window by definition; fanning it would reintroduce the very collision the
    // (window, panelId) identity exists to avoid.
    const onExternal = vi.fn();
    const sub = vi.fn(() => () => undefined);
    const store = withPanelScope({ ...delegate(), subscribe: sub }, backend());
    store.subscribe?.(onExternal);
    expect(sub).toHaveBeenCalledTimes(1); // the delegate's global/app feed, and only that
  });
});

describe('panelScopedValues', () => {
  it('flattens the framework map into the service shape', () => {
    expect(
      panelScopedValues(
        new Map([
          ['panel.a', { linkChannel: 'red', settings: { 'x.y': 3 } }],
          ['panel.b', { linkChannel: 'blue' }],
          ['panel.c', { settings: { 'x.y': 4, 'z.w': 5 } }],
        ])
      )
    ).toEqual([
      { scope: 'panel', key: 'panel.a', id: 'x.y', value: 3 },
      { scope: 'panel', key: 'panel.c', id: 'x.y', value: 4 },
      { scope: 'panel', key: 'panel.c', id: 'z.w', value: 5 },
    ]);
  });
});

describe('panelSignature', () => {
  it('changes when a panel value changes, and not when an unrelated field does', () => {
    const a = new Map([['panel.a', { linkChannel: 'red', settings: { 'x.y': 1 } }]]);
    const sameSettings = new Map([['panel.a', { linkChannel: 'blue', settings: { 'x.y': 1 } }]]);
    const changed = new Map([['panel.a', { linkChannel: 'red', settings: { 'x.y': 2 } }]]);
    expect(panelSignature(sameSettings)).toBe(panelSignature(a)); // a link change is not a settings change
    expect(panelSignature(changed)).not.toBe(panelSignature(a));
  });

  it('is order-independent, so map iteration order cannot cause a spurious save', () => {
    const one = new Map([
      ['panel.b', { settings: { 'x.y': 2 } }],
      ['panel.a', { settings: { 'x.y': 1 } }],
    ]);
    const other = new Map([
      ['panel.a', { settings: { 'x.y': 1 } }],
      ['panel.b', { settings: { 'x.y': 2 } }],
    ]);
    expect(panelSignature(one)).toBe(panelSignature(other));
  });
});
