import { describe, expect, it, vi } from 'vitest';

import { presentAction } from './action-presentation.js';
import type { ActionModel } from './interpreter.js';
import { SettingsService } from '@soliscode/settings';

const button = (over: Partial<ActionModel> = {}): ActionModel => ({
  id: 'b',
  label: 'Go',
  icon: 'save',
  target: { kind: 'builtin', action: 'settings' },
  ...over,
});

const toggle = (over: Partial<ActionModel> = {}): ActionModel => ({
  id: 't',
  label: 'Quick search',
  icons: { on: 'eye', off: 'eye-off' },
  control: 'toggle',
  target: { kind: 'setting', setting: 'grid.quickSearch', scope: 'panel' },
  ...over,
});

function service(value?: unknown): SettingsService {
  const svc = new SettingsService();
  svc.register({
    id: 'grid.quickSearch',
    title: 'Quick search',
    type: 'boolean',
    default: false,
    scopes: ['global', 'app', 'panel'],
  });
  if (value !== undefined) {
    void svc.accessor({ appId: 'a', panelId: 'p' }).set('grid.quickSearch', value, 'panel');
  }
  return svc;
}
const binding = (svc: SettingsService, ctx: Record<string, unknown> = { panel: { id: 'p' } }) => ({
  service: svc,
  appId: 'a',
  ctx,
});

describe('presentAction (ADR-0029 §1/§4)', () => {
  const opts = { enabled: true, onInvoke: vi.fn() };

  it('leaves `pressed` ABSENT for a button — a button is not an unpressed toggle', () => {
    expect(presentAction(button(), opts).pressed).toBeUndefined();
  });

  it('reads a settings-backed toggle through the surface accessor', () => {
    const on = presentAction(toggle(), { ...opts, settings: binding(service(true)) });
    const off = presentAction(toggle(), { ...opts, settings: binding(service(false)) });
    expect(on.pressed).toBe(true);
    expect(off.pressed).toBe(false);
  });

  it('picks the glyph from `icons` by state — the glyph IS the state', () => {
    expect(presentAction(toggle(), { ...opts, settings: binding(service(true)) }).icon).toBe('eye');
    expect(presentAction(toggle(), { ...opts, settings: binding(service(false)) }).icon).toBe(
      'eye-off'
    );
  });

  it('renders OFF, not broken, when the surface has no accessor', () => {
    // A surface that cannot host a settings toggle should degrade, not throw — the wiring bug is then
    // caught by that surface's own test rather than by a crash in an unrelated panel.
    const presented = presentAction(toggle(), opts);
    expect(presented.pressed).toBe(false);
    expect(presented.icon).toBe('eye-off');
  });

  it('does not decide the state by truthiness on a mis-declared setting', () => {
    // `get<T>` is an assertion, not a check (the #147 lesson). A string `'no'` is truthy, so
    // truthiness would render ON the state a user asked to be OFF.
    const svc = new SettingsService();
    svc.setMetadataDeclarations([
      {
        id: 'grid.quickSearch',
        title: 'Quick search',
        type: 'string',
        default: 'no',
        scopes: ['global', 'app', 'panel'],
      },
    ]);
    expect(presentAction(toggle(), { ...opts, settings: binding(svc) }).pressed).toBe(false);
  });

  it('carries the button fields through unchanged', () => {
    const presented = presentAction(button({ description: 'Save it' }), {
      ...opts,
      enabled: false,
    });
    expect(presented).toMatchObject({
      label: 'Go',
      icon: 'save',
      description: 'Save it',
      disabled: true,
    });
  });
});

describe('toggleAccessor — the read must use the scope the write uses (MR review round 2)', () => {
  const opts = { enabled: true, onInvoke: vi.fn() };

  it('a panel-scope toggle ignores a narrower VIEW override', () => {
    // The defect this exists for: a surface binds `{appId, panelId, viewId}`, so `accessor.get`
    // returns the cascade-EFFECTIVE value while the write goes to `target.scope`. An inherited
    // panel-scope toggle rendered over a view carrying a view override would read `true` and write
    // `false` one scope up — the effective value never changes and the control visibly does not move.
    const svc = new SettingsService();
    svc.register({
      id: 'grid.quickSearch',
      title: 'Quick search',
      type: 'boolean',
      default: false,
      scopes: ['global', 'app', 'panel', 'view'],
    });
    void svc
      .accessor({ appId: 'a', panelId: 'p', viewId: 'v' })
      .set('grid.quickSearch', true, 'view');

    const presented = presentAction(toggle(), {
      ...opts,
      settings: { service: svc, appId: 'a', ctx: { panel: { id: 'p' }, view: { id: 'v' } } },
    });
    // The view says true; the PANEL scope this action writes says nothing, so it is off.
    expect(presented.pressed).toBe(false);
  });

  it('an app-scope toggle ignores a panel override', () => {
    const svc = new SettingsService();
    svc.register({
      id: 'grid.quickSearch',
      title: 'Quick search',
      type: 'boolean',
      default: false,
      scopes: ['global', 'app', 'panel'],
    });
    void svc.accessor({ appId: 'a', panelId: 'p' }).set('grid.quickSearch', true, 'panel');

    const appToggle = toggle({
      target: { kind: 'setting', setting: 'grid.quickSearch', scope: 'app' },
    });
    expect(
      presentAction(appToggle, {
        ...opts,
        settings: { service: svc, appId: 'a', ctx: { panel: { id: 'p' } } },
      }).pressed
    ).toBe(false);
  });

  it('still sees an override AT its own scope', () => {
    const svc = new SettingsService();
    svc.register({
      id: 'grid.quickSearch',
      title: 'Quick search',
      type: 'boolean',
      default: false,
      scopes: ['global', 'app', 'panel'],
    });
    void svc.accessor({ appId: 'a', panelId: 'p' }).set('grid.quickSearch', true, 'panel');
    expect(
      presentAction(toggle(), {
        ...opts,
        settings: { service: svc, appId: 'a', ctx: { panel: { id: 'p' }, view: { id: 'v' } } },
      }).pressed
    ).toBe(true);
  });
});
