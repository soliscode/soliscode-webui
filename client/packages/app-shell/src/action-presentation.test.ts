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
const accessor = (svc: SettingsService) => svc.accessor({ appId: 'a', panelId: 'p' });

describe('presentAction (ADR-0029 §1/§4)', () => {
  const opts = { enabled: true, onInvoke: vi.fn() };

  it('leaves `pressed` ABSENT for a button — a button is not an unpressed toggle', () => {
    expect(presentAction(button(), opts).pressed).toBeUndefined();
  });

  it('leaves `pressed` absent for a dropdown too', () => {
    expect(presentAction(button({ control: 'dropdown' }), opts).pressed).toBeUndefined();
  });

  it('reads a settings-backed toggle through the surface accessor', () => {
    const on = presentAction(toggle(), { ...opts, settings: accessor(service(true)) });
    const off = presentAction(toggle(), { ...opts, settings: accessor(service(false)) });
    expect(on.pressed).toBe(true);
    expect(off.pressed).toBe(false);
  });

  it('picks the glyph from `icons` by state — the glyph IS the state', () => {
    expect(presentAction(toggle(), { ...opts, settings: accessor(service(true)) }).icon).toBe(
      'eye'
    );
    expect(presentAction(toggle(), { ...opts, settings: accessor(service(false)) }).icon).toBe(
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
    expect(presentAction(toggle(), { ...opts, settings: accessor(svc) }).pressed).toBe(false);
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
