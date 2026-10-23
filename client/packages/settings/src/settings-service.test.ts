import { afterEach, describe, expect, it, vi } from 'vitest';

import { SettingsService } from './settings-service.js';
import type {
  Scope,
  ScopedValue,
  SettingDeclaration,
  SettingsContext,
  SettingsStore,
} from './types.js';

// Restore any console.warn spy between tests so a discarded-value warning in one test can't inflate
// another's `toHaveBeenCalledOnce` (vitest doesn't auto-reset spies).
afterEach(() => {
  vi.restoreAllMocks();
});

const DECL: SettingDeclaration = {
  id: 'flash.ms',
  title: 'Flash duration',
  type: 'integer',
  default: 400,
  scopes: ['global', 'app', 'panel', 'view'],
};

const FULL_CTX = { panelId: 'panel.prices', viewId: 'view0', appId: 'demo' };

describe('SettingsService — registry', () => {
  it('registers, lists, and filters declarations by scope', () => {
    const svc = new SettingsService();
    svc.register(DECL);
    svc.register({ id: 'g.only', title: 'G', type: 'boolean', default: false, scopes: ['global'] });
    expect(svc.declarations().map((d) => d.id)).toEqual(['flash.ms', 'g.only']);
    expect(svc.declarations('view').map((d) => d.id)).toEqual(['flash.ms']);
  });

  it('is idempotent for an identical re-registration but throws on a conflicting one', () => {
    const svc = new SettingsService();
    svc.register(DECL);
    expect(() => {
      svc.register({ ...DECL });
    }).not.toThrow();
    expect(() => {
      svc.register({ ...DECL, default: 999 });
    }).toThrow(/conflicting/);
  });
});

describe('SettingsService — cascade', () => {
  it('resolves view > panel > app > global > default', async () => {
    const svc = new SettingsService();
    svc.register(DECL);
    const acc = svc.accessor(FULL_CTX);
    expect(acc.get('flash.ms')).toBe(400); // default

    await acc.set('flash.ms', 100, 'global');
    expect(acc.get('flash.ms')).toBe(100);
    await acc.set('flash.ms', 200, 'app');
    expect(acc.get('flash.ms')).toBe(200);
    await acc.set('flash.ms', 300, 'panel');
    expect(acc.get('flash.ms')).toBe(300);
    await acc.set('flash.ms', 500, 'view');
    expect(acc.get('flash.ms')).toBe(500); // most specific wins
  });

  it('a sibling view in the same panel holds an independent view-scope value', async () => {
    const svc = new SettingsService();
    svc.register(DECL);
    const a = svc.accessor({ panelId: 'p', viewId: 'a', appId: 'x' });
    const b = svc.accessor({ panelId: 'p', viewId: 'b', appId: 'x' });
    await a.set('flash.ms', 11, 'view');
    expect(a.get('flash.ms')).toBe(11);
    expect(b.get('flash.ms')).toBe(400); // unaffected
  });

  it('reset removes a scope value, falling back to the next', async () => {
    const svc = new SettingsService();
    svc.register(DECL);
    const acc = svc.accessor(FULL_CTX);
    await acc.set('flash.ms', 100, 'global');
    await acc.set('flash.ms', 500, 'view');
    await acc.reset('flash.ms', 'view');
    expect(acc.get('flash.ms')).toBe(100); // back to global
  });

  it('rejects a scope the declaration disallows or a context that lacks the scope key', async () => {
    const svc = new SettingsService();
    svc.register({ id: 'g.only', title: 'G', type: 'boolean', default: false, scopes: ['global'] });
    const acc = svc.accessor({});
    await expect(acc.set('g.only', true, 'view')).rejects.toThrow(/not allowed/);
    svc.register(DECL);
    await expect(svc.accessor({}).set('flash.ms', 1, 'view')).rejects.toThrow(/lacks the key/);
  });
});

describe('SettingsService — watch', () => {
  it('fires only when the effective value changes', async () => {
    const svc = new SettingsService();
    svc.register(DECL);
    const acc = svc.accessor(FULL_CTX);
    const cb = vi.fn();
    acc.watch<number>('flash.ms', cb);

    await acc.set('flash.ms', 1, 'global'); // default → 1
    expect(cb).toHaveBeenLastCalledWith(1);
    await acc.set('flash.ms', 2, 'view'); // 1 → 2
    expect(cb).toHaveBeenLastCalledWith(2);

    cb.mockClear();
    await acc.set('flash.ms', 9, 'global'); // view still wins; effective unchanged → no fire
    expect(cb).not.toHaveBeenCalled();
  });

  it('stops firing after unsubscribe', async () => {
    const svc = new SettingsService();
    svc.register(DECL);
    const acc = svc.accessor(FULL_CTX);
    const cb = vi.fn();
    const off = acc.watch('flash.ms', cb);
    off();
    await acc.set('flash.ms', 1, 'global');
    expect(cb).not.toHaveBeenCalled();
  });
});

describe('SettingsService — persistence', () => {
  it('persists writes through the injected store and loads them back', async () => {
    const saved: ScopedValue[] = [];
    const store: SettingsStore = {
      load: () => Promise.resolve([{ scope: 'global', key: '', id: 'flash.ms', value: 42 }]),
      save: (v) => {
        saved.push(v);
        return Promise.resolve();
      },
      remove: () => Promise.resolve(),
    };
    const svc = new SettingsService({ store });
    svc.register(DECL);
    await svc.load();
    expect(svc.accessor(FULL_CTX).get('flash.ms')).toBe(42); // loaded global value

    await svc.accessor(FULL_CTX).set('flash.ms', 7, 'view');
    expect(saved).toEqual([{ scope: 'view', key: 'panel.prices/view0', id: 'flash.ms', value: 7 }]);
  });

  it('a declaration registered AFTER load validates the values already loaded under it, and notifies (#275)', async () => {
    // An operator panel pack's settings arrive once the window's pack index settles, after load().
    const store: SettingsStore = {
      load: () =>
        Promise.resolve([
          { scope: 'global', key: '', id: 'probe.color', value: 42 },
          { scope: 'app', key: 'demo', id: 'probe.color', value: '#123456' },
        ]),
      save: () => Promise.resolve(),
      remove: () => Promise.resolve(),
    };
    const svc = new SettingsService({ store });
    await svc.load();
    const acc = svc.accessor({ appId: 'demo' });
    const watcher = vi.fn();
    acc.watch<string>('probe.color', watcher);
    svc.registerAll([
      {
        id: 'probe.color',
        title: 'Colour',
        type: 'color',
        default: undefined,
        scopes: ['global', 'app'],
      },
    ]);
    expect(acc.get('probe.color')).toBe('#123456');
    expect(watcher).toHaveBeenLastCalledWith('#123456');
    // The invalid global value was discarded, not kept to resurface when the app value is reset.
    await acc.reset('probe.color', 'app');
    expect(acc.get('probe.color')).toBeUndefined();
  });

  it('rolls back the optimistic local write when the store rejects', async () => {
    const store: SettingsStore = {
      load: () => Promise.resolve([]),
      save: () => Promise.reject(new Error('ws down')),
      remove: () => Promise.resolve(),
    };
    const svc = new SettingsService({ store });
    svc.register(DECL);
    const acc = svc.accessor(FULL_CTX);
    await expect(acc.set('flash.ms', 7, 'view')).rejects.toThrow('ws down');
    expect(acc.get('flash.ms')).toBe(400); // rolled back to default
  });

  it('rolls back a reset (restoring the prior value) when the store rejects the removal', async () => {
    let failRemove = false;
    const store: SettingsStore = {
      load: () => Promise.resolve([]),
      save: () => Promise.resolve(),
      remove: () => (failRemove ? Promise.reject(new Error('ws down')) : Promise.resolve()),
    };
    const svc = new SettingsService({ store });
    svc.register(DECL);
    const acc = svc.accessor(FULL_CTX);
    await acc.set('flash.ms', 500, 'view');
    failRemove = true;
    await expect(acc.reset('flash.ms', 'view')).rejects.toThrow('ws down');
    expect(acc.get('flash.ms')).toBe(500); // prior value restored
  });

  it('rolls same-key coalesced writes back to the pre-edit baseline (not an intermediate) on reject', async () => {
    const store: SettingsStore = {
      load: () => Promise.resolve([]),
      save: () => Promise.reject(new Error('ws down')),
      remove: () => Promise.resolve(),
    };
    const svc = new SettingsService({ store });
    svc.register(DECL);
    const acc = svc.accessor(FULL_CTX);
    // Two rapid edits to the SAME (id, scope); the second supersedes the first before either settles.
    const p1 = acc.set('flash.ms', 100, 'global');
    const p2 = acc.set('flash.ms', 200, 'global');
    await Promise.allSettled([p1, p2]);
    // Both revert to the pre-edit baseline (default) — NOT stuck at the intermediate 100 (split-brain).
    expect(acc.get('flash.ms')).toBe(400);
  });

  it('keeps the confirmed value when a superseding write fails after an earlier one persisted', async () => {
    // The earlier write (#1) persists; the superseding write (#2) fails — the value must stay at the
    // confirmed 100, not roll all the way back to the pre-streak default.
    let n = 0;
    const store: SettingsStore = {
      load: () => Promise.resolve([]),
      save: () => (++n === 1 ? Promise.resolve() : Promise.reject(new Error('down'))),
      remove: () => Promise.resolve(),
    };
    const svc = new SettingsService({ store });
    svc.register(DECL);
    const acc = svc.accessor(FULL_CTX);
    const p1 = acc.set('flash.ms', 100, 'global');
    const p2 = acc.set('flash.ms', 200, 'global');
    await p1; // persisted → advances the baseline to 100
    await expect(p2).rejects.toThrow('down');
    expect(acc.get('flash.ms')).toBe(100); // confirmed 100, not the pre-streak default
  });
});

describe('SettingsService — effective + hasOverride', () => {
  it('reports the effective value and the scope it came from', async () => {
    const svc = new SettingsService();
    svc.register(DECL);
    const ctx = { appId: 'demo' };
    expect(svc.effective('flash.ms', ctx)).toEqual({ value: 400, source: 'default' });

    await svc.accessor(ctx).set('flash.ms', 100, 'global');
    expect(svc.effective('flash.ms', ctx)).toEqual({ value: 100, source: 'global' });

    await svc.accessor(ctx).set('flash.ms', 200, 'app');
    expect(svc.effective('flash.ms', ctx)).toEqual({ value: 200, source: 'app' }); // narrower wins
  });

  it('reports an override at a scope independently of whether a narrower scope shadows it', async () => {
    const svc = new SettingsService();
    svc.register(DECL);
    const ctx = { appId: 'demo' };
    await svc.accessor(ctx).set('flash.ms', 100, 'global');
    await svc.accessor(ctx).set('flash.ms', 200, 'app');
    // `app` shadows in the effective cascade, but `global` still holds its own override.
    expect(svc.hasOverride('flash.ms', 'global', ctx)).toBe(true);
    expect(svc.hasOverride('flash.ms', 'app', ctx)).toBe(true);
    expect(svc.hasOverride('flash.ms', 'panel', { panelId: 'p' })).toBe(false);
  });
});

describe('SettingsService — metadata declarations', () => {
  const storeReturning = (values: ScopedValue[]): SettingsStore => ({
    load: () => Promise.resolve(values),
    save: () => Promise.resolve(),
    remove: () => Promise.resolve(),
  });
  const intDecl = (id: string, extra: Partial<SettingDeclaration> = {}): SettingDeclaration => ({
    id,
    title: id.toUpperCase(),
    type: 'integer',
    default: 0,
    scopes: ['global'],
    ...extra,
  });

  it('installs metadata declarations and drops removed ones, retaining their stored value', async () => {
    const svc = new SettingsService({
      store: storeReturning([
        { scope: 'global', key: '', id: 'a', value: 5 },
        { scope: 'global', key: '', id: 'b', value: 9 },
      ]),
    });
    svc.setMetadataDeclarations([intDecl('a'), intDecl('b')]);
    await svc.load();
    expect(svc.declarations().map((d) => d.id)).toEqual(['a', 'b']);
    expect(svc.accessor({}).get('a')).toBe(5);

    // A METADATA_UPDATE removes 'b': it stops rendering, but its stored value is retained (T13).
    svc.setMetadataDeclarations([intDecl('a')]);
    expect(svc.declarations().map((d) => d.id)).toEqual(['a']);
    expect(svc.accessor({}).get('b')).toBeUndefined(); // no declaration → not resolved

    // Re-adding 'b' surfaces the retained value.
    svc.setMetadataDeclarations([intDecl('a'), intDecl('b')]);
    expect(svc.accessor({}).get('b')).toBe(9);
  });

  it('never clobbers or drops a code/framework-registered declaration', () => {
    const svc = new SettingsService();
    svc.register(intDecl('x', { title: 'Code X' })); // framework/code declaration
    // Metadata declares the same id (ignored — code wins) plus a fresh 'y'.
    svc.setMetadataDeclarations([intDecl('x', { title: 'Meta X' }), intDecl('y')]);
    expect(svc.declarations().find((d) => d.id === 'x')?.title).toBe('Code X');
    expect(
      svc
        .declarations()
        .map((d) => d.id)
        .sort()
    ).toEqual(['x', 'y']);
    // A later metadata update WITHOUT 'x' must not delete the code declaration.
    svc.setMetadataDeclarations([intDecl('y')]);
    expect(svc.declarations().find((d) => d.id === 'x')?.title).toBe('Code X');
  });

  it('lets a later code registration claim a metadata id so an update cannot delete it', () => {
    const svc = new SettingsService();
    svc.setMetadataDeclarations([intDecl('x')]); // metadata-first
    svc.register(intDecl('x', { title: 'Code X' })); // code claims it (overwrites, no throw)
    expect(svc.declarations().find((d) => d.id === 'x')?.title).toBe('Code X');
    svc.setMetadataDeclarations([]); // a later metadata update drops everything metadata-owned
    expect(svc.declarations().find((d) => d.id === 'x')?.title).toBe('Code X'); // still present
  });

  it('rejects a NUL in a declaration id (the value-key separator)', () => {
    const nulId = `a${String.fromCharCode(0)}b`;
    const svc = new SettingsService();
    expect(() => {
      svc.register(intDecl(nulId));
    }).toThrow(/NUL/);
    svc.setMetadataDeclarations([intDecl(nulId), intDecl('ok')]);
    expect(svc.declarations().map((d) => d.id)).toEqual(['ok']); // the NUL id is dropped
  });

  it('replaces a tightened declaration without throwing and discards a now-invalid stored value', async () => {
    const svc = new SettingsService({
      store: storeReturning([{ scope: 'global', key: '', id: 'x', value: 5000 }]),
    });
    svc.setMetadataDeclarations([intDecl('x')]);
    await svc.load();
    expect(svc.accessor({}).get('x')).toBe(5000);

    vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    // Tighten the bound (max 100) across a metadata update — no throw; 5000 is now invalid → discarded.
    svc.setMetadataDeclarations([intDecl('x', { maximum: 100 })]);
    expect(svc.accessor({}).get('x')).toBe(0); // discarded → default
  });
});

describe('SettingsService — load validation', () => {
  const storeOf = (values: ScopedValue[]): SettingsStore => ({
    load: () => Promise.resolve(values),
    save: () => Promise.resolve(),
    remove: () => Promise.resolve(),
  });

  it('discards a stored value that violates its declaration (falls back through the cascade)', async () => {
    const svc = new SettingsService({
      store: storeOf([{ scope: 'global', key: '', id: 'mode', value: 'gone' }]),
    });
    // The stored 'gone' is no longer an allowed enum value (declaration tightened across versions).
    svc.register({
      id: 'mode',
      title: 'Mode',
      type: 'enum',
      values: ['light', 'dark'],
      default: 'light',
      scopes: ['global'],
    });
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    await svc.load();
    expect(svc.accessor({}).get('mode')).toBe('light'); // discarded → default
    expect(warn).toHaveBeenCalledOnce();
    warn.mockRestore();
  });

  it('discards a numeric value outside the declared bounds', async () => {
    const svc = new SettingsService({
      store: storeOf([{ scope: 'global', key: '', id: 'flash.ms', value: 999999 }]),
    });
    svc.register({ ...DECL, maximum: 5000 });
    vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    await svc.load();
    expect(svc.accessor(FULL_CTX).get('flash.ms')).toBe(400); // out of [_, 5000] → default
  });

  it('retains a value with no declaration yet, surfacing it once a matching declaration appears', async () => {
    const svc = new SettingsService({
      store: storeOf([{ scope: 'global', key: '', id: 'later', value: 5 }]),
    });
    await svc.load(); // no declaration for 'later' at load — retained, not rendered
    expect(svc.accessor({}).get('later')).toBeUndefined();
    svc.register({ id: 'later', title: 'Later', type: 'integer', default: 1, scopes: ['global'] });
    expect(svc.accessor({}).get('later')).toBe(5); // the retained value now resolves
  });

  it('discards a decimal (string) outside the declared bounds but retains one within', async () => {
    const overBounds = new SettingsService({
      store: storeOf([{ scope: 'global', key: '', id: 'px', value: '9999' }]),
    });
    overBounds.register({
      id: 'px',
      title: 'Px',
      type: 'decimal',
      default: '1.0',
      maximum: 100,
      scopes: ['global'],
    });
    vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    await overBounds.load();
    expect(overBounds.accessor({}).get('px')).toBe('1.0'); // '9999' > 100 → discarded → default

    const inBounds = new SettingsService({
      store: storeOf([{ scope: 'global', key: '', id: 'px', value: '42.5' }]),
    });
    inBounds.register({
      id: 'px',
      title: 'Px',
      type: 'decimal',
      default: '1.0',
      maximum: 100,
      scopes: ['global'],
    });
    await inBounds.load();
    expect(inBounds.accessor({}).get('px')).toBe('42.5'); // within bounds → retained
  });
});

describe('SettingsService — applyExternal (live cross-window sync, #99)', () => {
  const COLOR: SettingDeclaration = {
    id: 'theme.color',
    title: 'Theme',
    type: 'string',
    default: 'default',
    scopes: ['global'],
  };
  const DENSITY: SettingDeclaration = {
    id: 'theme.density',
    title: 'Density',
    type: 'string',
    default: 'comfortable',
    scopes: ['global'],
  };

  it('replaces the (scope,key) subset, removes absent ids, and notifies watchers', () => {
    const svc = new SettingsService();
    svc.registerAll([COLOR, DENSITY]);
    const acc = svc.accessor({ appId: 'demo' });
    const colorCb = vi.fn();
    const densityCb = vi.fn();
    acc.watch<string>('theme.color', colorCb);
    acc.watch<string>('theme.density', densityCb);

    // A remote window committed { theme.color: 'ocean', theme.density: 'compact' }.
    svc.applyExternal('global', '', [
      { id: 'theme.color', value: 'ocean' },
      { id: 'theme.density', value: 'compact' },
    ]);
    expect(acc.get<string>('theme.color')).toBe('ocean');
    expect(acc.get<string>('theme.density')).toBe('compact');
    expect(colorCb).toHaveBeenLastCalledWith('ocean');
    expect(densityCb).toHaveBeenLastCalledWith('compact');

    // A later remote state dropped theme.density (a reset): it must fall back to its default, and the color
    // that is absent-from-the-push-but... here only color remains → density removed → back to 'comfortable'.
    svc.applyExternal('global', '', [{ id: 'theme.color', value: 'ocean' }]);
    expect(acc.get<string>('theme.density')).toBe('comfortable'); // removed ⇒ declaration default
    expect(densityCb).toHaveBeenLastCalledWith('comfortable');
  });

  it('discards an externally-pushed value that violates its declaration (falls to the cascade)', () => {
    const svc = new SettingsService();
    svc.register({
      id: 'flash.ms',
      title: 'Flash',
      type: 'integer',
      default: 400,
      maximum: 1000,
      scopes: ['global'],
    });
    vi.spyOn(console, 'warn').mockImplementation(() => undefined);

    svc.applyExternal('global', '', [{ id: 'flash.ms', value: 9999 }]); // > maximum
    expect(svc.accessor({}).get('flash.ms')).toBe(400); // rejected ⇒ never applied ⇒ default
  });

  it('connectExternalSync wires store changes to applyExternal and is reversible (StrictMode-safe) (#99)', () => {
    const subs: Array<
      (scope: Scope, key: string, entries: Array<{ id: string; value: unknown }>) => void
    > = [];
    const store: SettingsStore = {
      load: () => Promise.resolve([]),
      save: () => Promise.resolve(),
      remove: () => Promise.resolve(),
      subscribe: (onExternal) => {
        subs.push(onExternal);
        return () => {
          const i = subs.indexOf(onExternal);
          if (i >= 0) {
            subs.splice(i, 1);
          }
        };
      },
    };
    const emitAll = (value: string): void => {
      for (const s of [...subs]) {
        s('global', '', [{ id: 'theme.color', value }]);
      }
    };
    const svc = new SettingsService({ store });
    svc.register(COLOR);

    const off = svc.connectExternalSync();
    emitAll('ocean');
    expect(svc.accessor({}).get<string>('theme.color')).toBe('ocean');

    // Unsubscribe (a StrictMode effect-cleanup) drops the live feed — a change is no longer applied…
    off();
    emitAll('teal');
    expect(svc.accessor({}).get<string>('theme.color')).toBe('ocean');

    // …and a RE-subscribe on the SAME service instance restores it (the remount re-runs the effect).
    const off2 = svc.connectExternalSync();
    emitAll('coral');
    expect(svc.accessor({}).get<string>('theme.color')).toBe('coral');
    off2();
  });

  it('does not touch an unrelated scope key', () => {
    const svc = new SettingsService();
    svc.register({ ...COLOR, scopes: ['global', 'app'] });
    // Seed an app-scope override, then push a GLOBAL external change — the app key must be untouched.
    void svc.accessor({ appId: 'demo' }).set('theme.color', 'app-teal', 'app');
    svc.applyExternal('global', '', [{ id: 'theme.color', value: 'global-ocean' }]);

    // The app override still wins the cascade for the demo app context.
    expect(svc.accessor({ appId: 'demo' }).get<string>('theme.color')).toBe('app-teal');
    // …and a context WITHOUT the app override sees the new global value.
    expect(svc.accessor({}).get<string>('theme.color')).toBe('global-ocean');
  });
});

describe('action items (ADR-0023)', () => {
  it('rejects a write against an action declaration (no value to hold)', async () => {
    const service = new SettingsService();
    service.register({
      id: 'chrome.themes',
      title: 'Themes',
      type: 'action',
      default: undefined,
      scopes: ['global'],
    });
    const accessor = service.accessor({});
    await expect(accessor.set('chrome.themes', true, 'global')).rejects.toThrow(/action item/);
    expect(accessor.get('chrome.themes')).toBeUndefined();
  });

  it('discards a persisted value against an action declaration at load', async () => {
    const service = new SettingsService({
      store: {
        load: () =>
          Promise.resolve([{ scope: 'global' as const, key: '', id: 'chrome.themes', value: 'x' }]),
        save: () => Promise.resolve(),
        remove: () => Promise.resolve(),
      },
    });
    service.register({
      id: 'chrome.themes',
      title: 'Themes',
      type: 'action',
      default: undefined,
      scopes: ['global'],
    });
    await service.load();
    expect(service.accessor({}).get('chrome.themes')).toBeUndefined();
  });
});

describe('injected per-type value validators (ADR-0026 §6, #143)', () => {
  const soundDecl: SettingDeclaration = {
    id: 'app.ping',
    title: 'Ping',
    type: 'soundRef',
    default: undefined,
    scopes: ['global'],
  };
  const ctx: SettingsContext = { appId: 'x' };
  const safe = (v: unknown): boolean =>
    typeof v === 'string' && v !== '' && !v.startsWith('//') && !/^[^/?#]*:/.test(v);

  it('applies the injected rule on write', async () => {
    const svc = new SettingsService({ valueValidators: { soundRef: safe } });
    svc.register(soundDecl);
    const acc = svc.accessor(ctx);
    await acc.set('app.ping', 'sounds/ping.mp3', 'global');
    expect(acc.get('app.ping')).toBe('sounds/ping.mp3');
    await expect(acc.set('app.ping', 'https://evil.example/a.mp3', 'global')).rejects.toThrow();
    expect(acc.get('app.ping')).toBe('sounds/ping.mp3'); // the rejected write left nothing behind
  });

  it('FAILS CLOSED when no validator is wired, and warns once', async () => {
    // The design gate's objection to injection was that a rule which is configuration can be
    // forgotten — and there are two composition roots to forget it in. So an unwired service
    // rejects rather than accepting anything.
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    const svc = new SettingsService();
    svc.register(soundDecl);
    const acc = svc.accessor(ctx);
    await expect(acc.set('app.ping', 'sounds/ping.mp3', 'global')).rejects.toThrow();
    await expect(acc.set('app.ping', 'sounds/other.mp3', 'global')).rejects.toThrow();
    expect(warn).toHaveBeenCalledTimes(1); // once per type, not per write
    expect(warn.mock.calls[0]?.[0]).toContain('soundRef');
    warn.mockRestore();
  });

  it('leaves types outside VALIDATOR_REQUIRED accepting values with no validator', () => {
    // Failing closed applies only where a rule is REQUIRED; a plain string setting is unaffected.
    expect(SettingsService.VALIDATOR_REQUIRED.has('soundRef')).toBe(true);
    expect(SettingsService.VALIDATOR_REQUIRED.has('string')).toBe(false);
  });

  it('accepts a plain string setting with no validator wired', async () => {
    const svc = new SettingsService();
    svc.register({ id: 'app.s', title: 'S', type: 'string', default: '', scopes: ['global'] });
    const acc = svc.accessor(ctx);
    await acc.set('app.s', 'anything://at all', 'global');
    expect(acc.get('app.s')).toBe('anything://at all');
  });

  it('discards a stored value the injected rule rejects, at load', async () => {
    // The rule must gate the load path too, or a value written before the rule existed survives.
    const stored = new Map<string, unknown>();
    const svc = new SettingsService({
      valueValidators: { soundRef: safe },
      store: {
        load: () =>
          Promise.resolve([
            {
              scope: 'global' as const,
              key: '',
              id: 'app.ping',
              value: 'https://evil.example/a.mp3',
            },
          ]),
        save: () => Promise.resolve(),
        remove: () => Promise.resolve(),
      },
    });
    svc.register(soundDecl);
    await svc.load();
    expect(svc.accessor(ctx).get('app.ping')).toBeUndefined();
    expect(stored.size).toBe(0);
  });

  it('accessor.validates answers without writing', () => {
    const svc = new SettingsService({ valueValidators: { soundRef: safe } });
    svc.register(soundDecl);
    const acc = svc.accessor(ctx);
    expect(acc.validates('app.ping', 'sounds/ping.mp3')).toBe(true);
    expect(acc.validates('app.ping', 'https://evil.example/a.mp3')).toBe(false);
    expect(acc.get('app.ping')).toBeUndefined(); // asking did not write
    // An undeclared id is accepted by set(), so validates() must agree or the widget would lie.
    expect(acc.validates('app.unknown', 'whatever')).toBe(true);
  });
});

describe('SettingsService — per-panel declared defaults (ADR-0045 D7, #273)', () => {
  const defaults = (
    panelId: string,
    value: unknown
  ): ReadonlyMap<string, ReadonlyMap<string, unknown>> =>
    new Map([[panelId, new Map([['flash.ms', value]])]]);

  it("replaces the declaration's default for that panel only, in view and panel contexts", () => {
    const svc = new SettingsService();
    svc.register(DECL);
    svc.setPanelDefaults(defaults('panel.prices', 800));
    expect(svc.accessor(FULL_CTX).get('flash.ms')).toBe(800);
    expect(svc.accessor({ panelId: 'panel.prices', appId: 'demo' }).get('flash.ms')).toBe(800);
    expect(
      svc.accessor({ panelId: 'panel.other', viewId: 'view0', appId: 'demo' }).get('flash.ms')
    ).toBe(400);
    expect(svc.accessor({ appId: 'demo' }).get('flash.ms')).toBe(400);
  });

  it('sits beneath every user-set scope: a global value still wins', async () => {
    const svc = new SettingsService();
    svc.register(DECL);
    svc.setPanelDefaults(defaults('panel.prices', 800));
    const acc = svc.accessor(FULL_CTX);
    await acc.set('flash.ms', 100, 'global');
    expect(acc.get('flash.ms')).toBe(100);
  });

  it('ignores a declared default its declaration rejects', () => {
    const svc = new SettingsService();
    svc.register({ ...DECL, maximum: 2000 });
    svc.setPanelDefaults(defaults('panel.prices', 5000));
    expect(svc.accessor(FULL_CTX).get('flash.ms')).toBe(400);
  });

  it('re-fires watchers when a republish changes the defaults', () => {
    const svc = new SettingsService();
    svc.register(DECL);
    const seen: unknown[] = [];
    const stop = svc.accessor(FULL_CTX).watch('flash.ms', (v) => seen.push(v));
    svc.setPanelDefaults(defaults('panel.prices', 800));
    svc.setPanelDefaults(defaults('panel.prices', 900));
    stop();
    expect(seen).toEqual([800, 900]);
  });
});
