import { describe, expect, it, vi } from 'vitest';

import { ThemeEngine, type StyleTarget } from './theme-engine.js';

/** A :root sink that records the last value written for each property. */
function recordingTarget(): StyleTarget & { props: Record<string, string> } {
  const props: Record<string, string> = {};
  return {
    props,
    setProperty(name, value) {
      props[name] = value;
    },
  };
}

describe('ThemeEngine', () => {
  it('defaults to built-in light + normal density and resolves concrete tokens', () => {
    const engine = new ThemeEngine();
    expect(engine.current()).toEqual({ color: 'theme.light', density: 'density.normal' });
    expect(engine.tokens()['--sc-color-bg']).toBe('#f7f9fb');
    expect(engine.tokens()['--sc-row-height']).toBe('28px');
  });

  it('writes the raw merged map (var() chains) to a registered :root sink', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    expect(target.props['--sc-ref-neutral-50']).toBe('#f7f9fb'); // concrete ramp
    expect(target.props['--sc-color-bg']).toBe('var(--sc-ref-neutral-50)'); // var chain, not flattened
    expect(target.props).toEqual({ ...engine.cssVariables() }); // applyTo writes exactly cssVariables()
  });

  it('switches color theme: re-applies to all sinks, re-resolves, and emits onChange', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    const onChange = vi.fn();
    engine.onChange(onChange);

    engine.setColorTheme('theme.dark');

    expect(engine.current().color).toBe('theme.dark');
    expect(engine.tokens()['--sc-color-bg']).toBe('#0f1318'); // dark neutral-950
    expect(target.props['--sc-color-bg']).toBe('var(--sc-ref-neutral-950)'); // re-applied raw
    expect(onChange).toHaveBeenCalledWith('color');
  });

  it('switches density independently and emits the density axis', () => {
    const engine = new ThemeEngine();
    const onChange = vi.fn();
    engine.onChange(onChange);
    engine.setDensity('density.compact');
    expect(engine.tokens()['--sc-row-height']).toBe('22px');
    expect(onChange).toHaveBeenCalledWith('density');
  });

  it('registers an app theme and lists it with provenance + mode', () => {
    const engine = new ThemeEngine();
    engine.registerThemes([
      { id: 'theme.brand', kind: 'color', mode: 'light', provenance: 'app', tokens: {} },
    ]);
    const summary = engine.list('color').find((t) => t.id === 'theme.brand');
    expect(summary).toEqual({ id: 'theme.brand', kind: 'color', mode: 'light', provenance: 'app' });
    engine.setColorTheme('theme.brand'); // empty overlay → falls back to base light tokens, no throw
    expect(engine.tokens()['--sc-color-bg']).toBe('#f7f9fb');
  });

  it('falls back to a built-in default when the selected theme is unknown (keeps the preference)', () => {
    const engine = new ThemeEngine();
    engine.setColorTheme('theme.does-not-exist');
    expect(engine.current().color).toBe('theme.does-not-exist'); // preference preserved
    expect(engine.tokens()['--sc-color-bg']).toBe('#f7f9fb'); // renders the fallback
  });

  it('osSyncPair returns the app-designated default light/dark ids', () => {
    const engine = new ThemeEngine({ defaultColor: 'theme.light', defaultDark: 'theme.dark' });
    expect(engine.osSyncPair()).toEqual({ light: 'theme.light', dark: 'theme.dark' });
  });

  it('re-registering the active theme with new tokens repaints registered sinks (live update)', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    expect(target.props['--sc-color-bg']).toBe('var(--sc-ref-neutral-50)');
    // A METADATA_UPDATE replaces the active light theme with an app theme overriding the bg.
    engine.registerThemes([
      {
        id: 'theme.light',
        kind: 'color',
        mode: 'light',
        provenance: 'app',
        tokens: { semantic: { '--sc-color-bg': '#abcdef' } },
      },
    ]);
    expect(target.props['--sc-color-bg']).toBe('#abcdef'); // re-applied without an explicit switch
    expect(engine.tokens()['--sc-color-bg']).toBe('#abcdef');
  });

  it('mode() reflects the active color theme mode', () => {
    const engine = new ThemeEngine();
    expect(engine.mode()).toBe('light');
    engine.setColorTheme('theme.dark');
    expect(engine.mode()).toBe('dark');
  });
});
