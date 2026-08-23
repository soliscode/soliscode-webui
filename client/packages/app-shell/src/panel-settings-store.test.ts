/**
 * The panel-scope store arm (ADR-0028, #146) — the half that decides where a panel override lives.
 */
import { SettingsService } from '@soliscode/settings';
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

  it('ignores a link-only entry, so linking a panel is not a settings change', () => {
    // Mapping a settings-free entry to `{}` put link-only panels in the signature, so linking or
    // unlinking one changed it — and the next unrelated global write scheduled a workspace save for
    // a panel-scope change that never happened.
    const none = new Map<string, PanelFramework>();
    const linked = new Map<string, PanelFramework>([['panel.a', { linkChannel: 'red' }]]);
    const alsoLinked = new Map<string, PanelFramework>([
      ['panel.a', { linkChannel: 'red' }],
      ['panel.b', { linkChannel: 'blue' }],
    ]);
    expect(panelSignature(linked)).toBe(panelSignature(none));
    expect(panelSignature(alsoLinked)).toBe(panelSignature(none));
    // ...and an empty settings map is the same as none at all.
    expect(panelSignature(new Map([['panel.a', { settings: {} }]]))).toBe(panelSignature(none));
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

describe('a panel write schedules a workspace save (the ordering that lost it)', () => {
  // The bug this pins: `SettingsService.write()` notifies listeners BEFORE awaiting `store.save()`,
  // so a listener that samples the framework map synchronously sees the state from before the store
  // wrote — an unchanged signature, no save scheduled, and the override gone on the next reload. It
  // survived a manual round-trip check because an unrelated event happened to schedule a save inside
  // the debounce window, which is exactly why this is a test and not an eyeball.
  const declaration = {
    id: 'chrome.panel-header.labelStyle',
    title: 'Panel header label style',
    type: 'enum' as const,
    default: 'both',
    values: ['icon', 'text', 'both'],
    scopes: ['global' as const, 'app' as const, 'panel' as const],
  };

  const wire = () => {
    const framework = new Map<string, PanelFramework>();
    const svc = new SettingsService({ store: withPanelScope(delegate(), { framework }) });
    svc.register(declaration);
    let signature = panelSignature(framework);
    const scheduled = vi.fn();
    // The shell's subscription, verbatim in shape: sample on a MICROTASK, after the store's write.
    svc.onChange(() => {
      queueMicrotask(() => {
        const next = panelSignature(framework);
        if (next !== signature) {
          signature = next;
          scheduled();
        }
      });
    });
    return { svc, framework, scheduled };
  };

  it('schedules a save for a panel write', async () => {
    const { svc, scheduled } = wire();
    await svc
      .accessor({ appId: 'a', panelId: 'panel.p' })
      .set('chrome.panel-header.labelStyle', 'icon', 'panel');
    await Promise.resolve();
    expect(scheduled).toHaveBeenCalled();
  });

  it('schedules a save for a panel RESET, which is the same ordering', async () => {
    const { svc, scheduled } = wire();
    const acc = svc.accessor({ appId: 'a', panelId: 'panel.p' });
    await acc.set('chrome.panel-header.labelStyle', 'icon', 'panel');
    await Promise.resolve();
    scheduled.mockClear();
    await acc.reset('chrome.panel-header.labelStyle', 'panel');
    await Promise.resolve();
    expect(scheduled).toHaveBeenCalled();
  });

  it('does NOT schedule a save for a global write', async () => {
    // The gate's whole purpose: the change feed carries global/app writes too, and rewriting an
    // unchanged workspace document on each of those is pure noise.
    const { svc, scheduled } = wire();
    await svc.accessor({}).set('chrome.panel-header.labelStyle', 'icon', 'global');
    await Promise.resolve();
    expect(scheduled).not.toHaveBeenCalled();
  });
});

describe('a suppressed save is retried, not consumed (the boot window)', () => {
  // `scheduleSave` is suppressed during restore, before the initial load settles, and while a move
  // is pending. A subscription that advanced its signature regardless would CONSUME the change: the
  // override stays live in memory and is never written, with no dirty bit to replay. So the shell
  // advances only when the save really landed, and re-runs the check when the gate opens.
  const wire = () => {
    const framework = new Map<string, PanelFramework>();
    const svc = new SettingsService({ store: withPanelScope(delegate(), { framework }) });
    svc.register({
      id: 'chrome.panel-header.labelStyle',
      title: 'Panel header label style',
      type: 'enum' as const,
      default: 'both',
      values: ['icon', 'text', 'both'],
      scopes: ['global' as const, 'app' as const, 'panel' as const],
    });
    let signature = panelSignature(framework);
    let gateOpen = false;
    const saved = vi.fn();
    const scheduleSave = (): boolean => {
      if (!gateOpen) {
        return false;
      }
      saved();
      return true;
    };
    const sync = (): void => {
      const next = panelSignature(framework);
      if (next === signature) {
        return;
      }
      if (scheduleSave()) {
        signature = next;
      }
    };
    svc.onChange(() => {
      queueMicrotask(sync);
    });
    return {
      svc,
      saved,
      openGate: () => {
        gateOpen = true;
        sync();
      },
    };
  };

  it('writes the override once the gate opens, having written nothing before', async () => {
    const { svc, saved, openGate } = wire();
    await svc
      .accessor({ appId: 'a', panelId: 'panel.p' })
      .set('chrome.panel-header.labelStyle', 'icon', 'panel');
    await Promise.resolve();
    expect(saved).not.toHaveBeenCalled(); // suppressed, as designed

    openGate();
    expect(saved).toHaveBeenCalled(); // ...and not forgotten
  });

  it('does not re-save an unchanged signature when the gate opens', async () => {
    const { saved, openGate } = wire();
    await Promise.resolve();
    openGate();
    expect(saved).not.toHaveBeenCalled();
  });
});
