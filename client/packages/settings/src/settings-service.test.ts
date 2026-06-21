import { describe, expect, it, vi } from 'vitest';

import { SettingsService } from './settings-service.js';
import type { ScopedValue, SettingDeclaration, SettingsStore } from './types.js';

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
});
