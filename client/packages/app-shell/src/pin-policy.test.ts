import { describe, expect, it } from 'vitest';
import type { Scope, SettingsAccessor } from '@soliscode/settings';

import { parseAppModel, type ActionRegistry } from './interpreter.js';
import {
  capSurface,
  MAX_PINS,
  movePin,
  pinnableIn,
  readPins,
  resetPins,
  togglePin,
  TOPBAR_PINS_ID,
} from './pin-policy.js';

function fakeAccessor(initial?: string): {
  accessor: SettingsAccessor;
  writes: { value: string; scope: Scope }[];
} {
  let stored = initial;
  const writes: { value: string; scope: Scope }[] = [];
  const accessor = {
    get: (id: string) => (id === TOPBAR_PINS_ID ? stored : undefined),
    set: (id: string, value: unknown, scope: Scope) => {
      stored = value as string;
      writes.push({ value: value as string, scope });
      return Promise.resolve();
    },
  } as unknown as SettingsAccessor;
  return { accessor, writes };
}

const DEFAULT = ['theme.color', 'theme.density', 'chrome.themes'];

describe('readPins (ADR-0023 stored-value contract)', () => {
  it('returns the parsed stored list when structurally valid', () => {
    const { accessor } = fakeAccessor('["a","b"]');
    expect(readPins(accessor, DEFAULT)).toEqual(['a', 'b']);
  });

  it('falls back to the emitted default on malformed JSON / non-array / non-string entries', () => {
    for (const bad of ['not json', '"a"', '{"a":1}', '["a",7]']) {
      const { accessor } = fakeAccessor(bad);
      expect(readPins(accessor, DEFAULT), bad).toEqual(DEFAULT);
    }
    expect(readPins(fakeAccessor(undefined).accessor, DEFAULT)).toEqual(DEFAULT);
  });

  it('normalizes on read: first-wins dedupe, and does NOT cap', () => {
    const { accessor } = fakeAccessor(JSON.stringify(['a', 'b', 'a']));
    expect(readPins(accessor, DEFAULT)).toEqual(['a', 'b']);
    // The cap moved to the RENDERED SURFACE (ADR-0029 §6). A `view-toolbar` list is the union of every
    // pinned action across every view in the app, so capping the stored list would silently drop the
    // tail of a document that publishes clean — and cut the GLOBAL entries first, the ones that appear
    // on every toolbar. Reading is where the whole list must survive.
    const big = Array.from({ length: MAX_PINS + 5 }, (_, i) => `id${String(i)}`);
    const capped = fakeAccessor(JSON.stringify(big));
    expect(readPins(capped.accessor, DEFAULT)).toHaveLength(MAX_PINS + 5);
    expect(capSurface(readPins(capped.accessor, DEFAULT))).toHaveLength(MAX_PINS);
  });
});

describe('togglePin (copy-on-write + scope-aware prune)', () => {
  const ctx = (accessor: SettingsAccessor, resolves: (id: string) => boolean) =>
    ({
      accessor,
      container: 'topbar',
      defaultList: DEFAULT,
      pinnableHere: resolves,
      frameworkIds: ['theme.color', 'theme.density', 'chrome.themes'],
    }) as const;

  it('a first toggle copies the EFFECTIVE list (default) plus the change', async () => {
    const { accessor, writes } = fakeAccessor(undefined);
    await togglePin(
      'my.rate',
      'app',
      ctx(accessor, () => true)
    );
    expect(writes).toHaveLength(1);
    expect(writes[0]?.scope).toBe('app');
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual([...DEFAULT, 'my.rate']);
  });

  it('unpins by removal', async () => {
    const { accessor, writes } = fakeAccessor(JSON.stringify(['theme.color', 'my.rate']));
    await togglePin(
      'my.rate',
      'global',
      ctx(accessor, () => true)
    );
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual(['theme.color']);
  });

  it('an APP-scope write prunes anything that does not resolve in this app', async () => {
    const { accessor, writes } = fakeAccessor(JSON.stringify(['other.app.pin', 'theme.color']));
    await togglePin(
      'my.rate',
      'app',
      ctx(accessor, (id) => id !== 'other.app.pin')
    );
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual(['theme.color', 'my.rate']);
  });

  it('a GLOBAL-scope write PRESERVES app-declared ids unknown here (valid in another app)', async () => {
    const { accessor, writes } = fakeAccessor(JSON.stringify(['other.app.pin', 'theme.color']));
    await togglePin(
      'my.rate',
      'global',
      ctx(accessor, (id) => id !== 'other.app.pin')
    );
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual(['other.app.pin', 'theme.color', 'my.rate']);
  });

  it('a GLOBAL-scope write DOES prune a stale framework id', async () => {
    const { accessor, writes } = fakeAccessor(JSON.stringify(['chrome.themes', 'theme.color']));
    // Simulate chrome.themes no longer resolving (a future framework change).
    await togglePin(
      'my.rate',
      'global',
      ctx(accessor, (id) => id !== 'chrome.themes')
    );
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual(['theme.color', 'my.rate']);
  });
});

describe('the WRITE predicate is container-aware and instance-AGNOSTIC (ADR-0029 §6)', () => {
  function containerAccessor(
    container: string,
    initial?: string
  ): {
    accessor: SettingsAccessor;
    writes: { value: string; scope: Scope }[];
  } {
    const id = `chrome.${container}.pins`;
    let stored = initial;
    const writes: { value: string; scope: Scope }[] = [];
    const accessor = {
      get: (got: string) => (got === id ? stored : undefined),
      set: (_id: string, value: unknown, scope: Scope) => {
        stored = value as string;
        writes.push({ value: value as string, scope });
        return Promise.resolve();
      },
      reset: (_id: string, scope: Scope) => {
        stored = undefined;
        writes.push({ value: '<reset>', scope });
        return Promise.resolve();
      },
    } as unknown as SettingsAccessor;
    return { accessor, writes };
  }

  const ctxFor = (accessor: SettingsAccessor, pinnable: (id: string) => boolean) =>
    ({
      accessor,
      container: 'view-toolbar',
      defaultList: [],
      pinnableHere: pinnable,
      frameworkIds: [],
    }) as const;

  it('a write from ONE surface keeps entries belonging to another panel', async () => {
    // The defect this predicate exists to prevent: `togglePin` rewrites the WHOLE list, so if
    // "resolves" meant "resolves on the surface I am looking at", pinning something while viewing
    // panel.prices would silently delete every panel.blotter entry from the app-scoped list.
    const stored = JSON.stringify([
      'action:view:panel.blotter/grid#cancel',
      'action:view:panel.prices/grid#zoom',
    ]);
    const { accessor, writes } = containerAccessor('view-toolbar', stored);
    // Instance-agnostic: both actions ARE pinnable in `view-toolbar` somewhere in this app.
    await togglePin(
      'action:view:panel.prices/grid#chart',
      'app',
      ctxFor(accessor, (id) => id.startsWith('action:view:'))
    );
    expect(JSON.parse(writes[0]?.value ?? '[]')).toEqual([
      'action:view:panel.blotter/grid#cancel',
      'action:view:panel.prices/grid#zoom',
      'action:view:panel.prices/grid#chart',
    ]);
  });

  it('prunes an entry that is not pinnable in THIS container', async () => {
    // A view-only action must not survive in the topbar list forever: "resolves anywhere in this app"
    // alone would keep it, which is why the predicate carries the container too.
    const stored = JSON.stringify(['action:view:p/v#only-view', 'action:global:#everywhere']);
    const { accessor, writes } = containerAccessor('view-toolbar', stored);
    await togglePin(
      'action:global:#other',
      'app',
      ctxFor(accessor, (id) => id !== 'action:view:p/v#only-view')
    );
    expect(JSON.parse(writes[0]?.value ?? '[]')).toEqual([
      'action:global:#everywhere',
      'action:global:#other',
    ]);
  });

  it('movePin reorders by one place and is a no-op at either end', async () => {
    const { accessor, writes } = containerAccessor('view-toolbar', JSON.stringify(['a', 'b', 'c']));
    const ctx = ctxFor(accessor, () => true);
    await movePin('c', -1, 'app', ctx);
    expect(JSON.parse(writes[0]?.value ?? '[]')).toEqual(['a', 'c', 'b']);
    await movePin('a', -1, 'app', ctx);
    expect(writes).toHaveLength(1); // already first — nothing written, no settings churn
    await movePin('not-pinned', 1, 'app', ctx);
    expect(writes).toHaveLength(1);
  });

  it('resetPins clears the override at that scope rather than writing an empty list', async () => {
    // Writing `[]` would be an override meaning "deliberately bare"; reset must remove the override so
    // the cascade falls through to global and then the emitted default.
    const { accessor, writes } = containerAccessor('view-toolbar', JSON.stringify(['a']));
    await resetPins(
      'app',
      ctxFor(accessor, () => true)
    );
    expect(writes).toEqual([{ value: '<reset>', scope: 'app' }]);
  });
});

describe('pinnableIn — the ONE write-time predicate both writers share (ADR-0029 §6)', () => {
  const registry = (): ActionRegistry => {
    const model = parseAppModel(
      JSON.stringify({
        metadataVersion: '1.9',
        app: { id: 'a', version: '1' },
        actions: [
          {
            name: 'save',
            label: 'Save',
            target: { builtin: 'settings' },
            toolbars: { topbar: 'pinned' },
          },
          { name: 'plain', label: 'Plain', target: { builtin: 'settings' } },
        ],
        panels: [
          {
            id: 'panel.x',
            title: 'X',
            actions: [
              {
                name: 'exp',
                label: 'Exp',
                target: { builtin: 'settings' },
                toolbars: { 'panel-header': 'pinned' },
              },
            ],
            view: { id: 'grid', type: 'custom' },
          },
        ],
      })
    );
    return model.actions;
  };

  it('keeps an action pin the SETTINGS-only predicate would have deleted', async () => {
    // The blocker: the Settings dialog's per-row pin toggle writes this same list, and its predicate
    // was still settings-only. Toggling any settings row at app scope therefore pruned every
    // `action:` entry — including ones the document seeded, so a user who never opened the pin editor
    // lost their toolbar actions on an unrelated click.
    const { accessor, writes } = fakeAccessor(
      JSON.stringify(['theme.color', 'action:global:#save'])
    );
    await togglePin('theme.density', 'app', {
      accessor,
      container: 'topbar',
      defaultList: DEFAULT,
      pinnableHere: pinnableIn('topbar', {
        settingPinnable: (id) => DEFAULT.includes(id) || id === 'theme.density',
        actions: registry(),
      }),
      frameworkIds: ['theme.color', 'theme.density', 'chrome.themes'],
    });
    expect(JSON.parse(writes[0]?.value ?? '[]')).toEqual([
      'theme.color',
      'action:global:#save',
      'theme.density',
    ]);
  });

  it('still prunes an action that is not pinnable in THIS container', () => {
    const isPinnable = pinnableIn('topbar', {
      settingPinnable: () => false,
      actions: registry(),
    });
    expect(isPinnable('action:global:#save')).toBe(true);
    expect(isPinnable('action:global:#plain')).toBe(false); // declares no `toolbars.topbar`
    expect(isPinnable('action:panel:panel.x#exp')).toBe(false); // below top-bar scope
    expect(isPinnable('action:global:#gone')).toBe(false); // no such action
  });
});
