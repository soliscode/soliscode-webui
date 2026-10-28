import { describe, expect, it, vi } from 'vitest';

import type { ThemeDefinition } from './tokens.js';
import { BUILTIN_THEMES } from './built-in-themes.js';
import { ThemeEngine, type StyleTarget, type ThemeStore } from './theme-engine.js';
import { isTokenValue } from './token-values.js';
import { UI_FONT_FAMILY } from './ui-font.js';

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
    expect(engine.tokens()['--sc-color-bg-base']).toBe('#f5f5f5');
    expect(engine.tokens()['--sc-row-height']).toBe('28px');
  });

  it('writes the raw merged map (var() chains) to a registered :root sink', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    expect(target.props['--sc-color-bg-base']).toBe('#f5f5f5'); // anchor: literal value
    expect(target.props['--sc-table-header-bg']).toBe('var(--sc-color-bg-base)'); // component alias, var chain
    // applyTo writes exactly cssVariables() plus the two ride-along standard properties: color-scheme
    // (#116) and font-family (#225). Exhaustive on purpose — it is what catches a property quietly
    // added to or dropped from the write path.
    expect(target.props).toEqual({
      ...engine.cssVariables(),
      'color-scheme': 'light',
      'font-family': UI_FONT_FAMILY,
    });
  });

  /**
   * The UI font rides along to EVERY registered sink (#225).
   *
   * Two sinks, because that is the load-bearing claim: the main window and each detached dialog
   * window register separately (`app-shell.tsx` and `dialog-window-shell.tsx` both call `applyTo`
   * with their own document root), and a font written only to the first would leave a detached dialog
   * in the UA serif. Also asserted across a theme switch, since `applyAll` is the path a switch takes.
   */
  it('writes the UI font to every registered sink, and keeps it across a switch (#225)', () => {
    const engine = new ThemeEngine();
    const main = recordingTarget();
    const dialogWindow = recordingTarget();
    engine.applyTo(main);
    engine.applyTo(dialogWindow);

    expect(main.props['font-family']).toBe(UI_FONT_FAMILY);
    expect(dialogWindow.props['font-family']).toBe(UI_FONT_FAMILY);

    engine.setColorTheme('theme.dark');
    expect(main.props['font-family']).toBe(UI_FONT_FAMILY);
    expect(dialogWindow.props['font-family']).toBe(UI_FONT_FAMILY);
  });

  /**
   * The font is NOT a theme token: it must not appear in the token map, or it would be an `--sc-*`
   * property the server's bundled token base does not know, and a theme that referenced it would be
   * refused at publish ("theme references unknown token"). This is the assertion that keeps it on the
   * standard-property side of that line.
   */
  it('does not put the UI font into the token map (#225)', () => {
    const engine = new ThemeEngine();
    const names = Object.keys(engine.cssVariables());
    expect(names.filter((n) => n.includes('font-family'))).toEqual([]);
    expect(engine.tokens()['--sc-font-family' as `--sc-${string}`]).toBeUndefined();
  });

  it('writes color-scheme with the theme mode so native scrollbars and controls follow (#116)', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    expect(target.props['color-scheme']).toBe('light');

    engine.setColorTheme('theme.dark');
    expect(target.props['color-scheme']).toBe('dark');

    engine.setColorTheme('theme.light');
    expect(target.props['color-scheme']).toBe('light');
  });

  it('switches color theme: re-applies to all sinks, re-resolves, and emits onChange', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    const onChange = vi.fn();
    engine.onChange(onChange);

    engine.setColorTheme('theme.dark');

    expect(engine.current().color).toBe('theme.dark');
    expect(engine.tokens()['--sc-color-bg-base']).toBe('#141414'); // dark anchor
    expect(target.props['--sc-color-bg-base']).toBe('#141414'); // re-applied raw (literal anchor)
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
    expect(engine.tokens()['--sc-color-bg-base']).toBe('#f5f5f5');
  });

  it('skips a cyclic app theme (fail-closed) but keeps valid siblings and never crashes (#88)', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    // A THROUGH-BASE cycle: the overlay points bg-base at a component token that (in the built-in base)
    // aliases back to bg-base — bg-base → table-header-bg → bg-base. Flattening this throws, which pre-#88
    // would take down the shell at registration (or on a later switch to it).
    const skipped = engine.registerThemes([
      {
        id: 'theme.cyclic',
        kind: 'color',
        mode: 'light',
        provenance: 'app',
        tokens: { semantic: { '--sc-color-bg-base': 'var(--sc-table-header-bg)' } },
      },
      {
        id: 'theme.good',
        kind: 'color',
        mode: 'light',
        provenance: 'app',
        tokens: { semantic: { '--sc-color-primary': '#abcdef' } },
      },
    ]);

    // The cyclic theme is reported + never registered (so it can't be listed OR selected); the valid
    // sibling in the same batch still registers.
    expect(skipped.map((s) => s.id)).toEqual(['theme.cyclic']);
    expect(skipped[0]?.reason ?? '').toMatch(/cycle/);
    expect(engine.list('color').some((t) => t.id === 'theme.cyclic')).toBe(false);
    expect(engine.list('color').some((t) => t.id === 'theme.good')).toBe(true);

    // Even selecting the skipped id must not throw — it renders the built-in base, not a crash.
    expect(() => {
      engine.setColorTheme('theme.cyclic');
    }).not.toThrow();
    expect(engine.tokens()['--sc-color-bg-base']).toBe('#f5f5f5');
  });

  it('skips a cyclic DENSITY theme too (its tokens are in the flattened merged map) (#88)', () => {
    const engine = new ThemeEngine();
    // A self-referential density token is folded into the merged map and would throw at recompute just
    // like a color cycle — the guard must cover density themes, not only color ones.
    const skipped = engine.registerThemes([
      {
        id: 'density.cyclic',
        kind: 'density',
        provenance: 'app',
        tokens: { '--sc-row-height': 'var(--sc-row-height)' },
      },
      {
        id: 'density.ok',
        kind: 'density',
        provenance: 'app',
        tokens: { '--sc-row-height': '30px' },
      },
    ]);
    expect(skipped.map((s) => s.id)).toEqual(['density.cyclic']);
    expect(engine.list('density').some((t) => t.id === 'density.cyclic')).toBe(false);
    expect(engine.list('density').some((t) => t.id === 'density.ok')).toBe(true);
    expect(() => {
      engine.setDensity('density.cyclic');
    }).not.toThrow();
  });

  it('renders the built-in base (no crash) when the active color×density PAIR cross-cycles (#88)', () => {
    const engine = new ThemeEngine();
    // A color token referencing a density token and a density token referencing that color token: each
    // RESOLVES against the default partner (row-height is a literal in DENSITY_NORMAL; bg-base a literal in
    // THEME_LIGHT), so the per-theme guard skips neither — but the specific pair cross-cycles.
    const skipped = engine.registerThemes([
      {
        // Dark mode, so the fallback's mode assertion below is meaningful (fallback is the LIGHT base).
        id: 'theme.cross',
        kind: 'color',
        mode: 'dark',
        provenance: 'app',
        tokens: { semantic: { '--sc-color-bg-base': 'var(--sc-row-height)' } },
      },
      {
        id: 'density.cross',
        kind: 'density',
        provenance: 'app',
        tokens: { '--sc-row-height': 'var(--sc-color-bg-base)' },
      },
    ]);
    expect(skipped).toEqual([]); // neither is an isolated cycle

    // Selecting the cross-cycling pair must not throw — recompute falls back to the built-in base.
    expect(() => {
      engine.setColorTheme('theme.cross');
      engine.setDensity('density.cross');
    }).not.toThrow();
    expect(engine.tokens()['--sc-color-bg-base']).toBe('#f5f5f5'); // fell back to the LIGHT base, not a crash
    expect(engine.tokens()['--sc-row-height']).toBe('28px');
    expect(engine.mode()).toBe('light'); // mode tracks the light base we fell back to, NOT the dark selection
  });

  it('falls back to a built-in default when the selected theme is unknown (keeps the preference)', () => {
    const engine = new ThemeEngine();
    engine.setColorTheme('theme.does-not-exist');
    expect(engine.current().color).toBe('theme.does-not-exist'); // preference preserved
    expect(engine.tokens()['--sc-color-bg-base']).toBe('#f5f5f5'); // renders the fallback
  });

  it('osSyncPair returns the app-designated default light/dark ids', () => {
    const engine = new ThemeEngine({ defaultColor: 'theme.light', defaultDark: 'theme.dark' });
    expect(engine.osSyncPair()).toEqual({ light: 'theme.light', dark: 'theme.dark' });
  });

  it('re-registering the active theme with new tokens repaints registered sinks (live update)', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    expect(target.props['--sc-color-bg-base']).toBe('#f5f5f5');
    // A METADATA_UPDATE replaces the active light theme with an app theme overriding the bg — and it
    // uses the PRE-ADR-0020 token name, exercising the read-time alias map (→ --sc-color-bg-base).
    engine.registerThemes([
      {
        id: 'theme.light',
        kind: 'color',
        mode: 'light',
        provenance: 'app',
        tokens: { semantic: { '--sc-color-bg': '#abcdef' } },
      },
    ]);
    expect(target.props['--sc-color-bg-base']).toBe('#abcdef'); // aliased + re-applied without a switch
    expect(engine.tokens()['--sc-color-bg-base']).toBe('#abcdef');
  });

  it('mode() reflects the active color theme mode', () => {
    const engine = new ThemeEngine();
    expect(engine.mode()).toBe('light');
    engine.setColorTheme('theme.dark');
    expect(engine.mode()).toBe('dark');
  });
});

/** An in-memory ThemeStore capturing put/delete and replaying list (the @soliscode/settings port). */
function fakeStore(): ThemeStore & { saved: ThemeDefinition[]; deleted: string[] } {
  const saved: ThemeDefinition[] = [];
  const deleted: string[] = [];
  return {
    saved,
    deleted,
    list: () => Promise.resolve([...saved]),
    put: (theme) => {
      saved.push(theme);
      return Promise.resolve(theme.id);
    },
    delete: (id) => {
      deleted.push(id);
      return Promise.resolve();
    },
  };
}

describe('ThemeEngine user-theme authoring', () => {
  it('createTheme returns a draft seeded from the active theme (mode preserved)', () => {
    const engine = new ThemeEngine();
    engine.setColorTheme('theme.dark');
    const draft = engine.createTheme();
    expect(draft.mode).toBe('dark');
    // The editable layer is the semantic anchors (built-ins carry no seeds — Tier-0 is optional now).
    expect(draft.semantic['--sc-color-bg-base']).toBe('#141414');
    expect(draft.id).toMatch(/^user\./);
  });

  it('copyTheme produces a fresh owned draft preserving the source mode', () => {
    const engine = new ThemeEngine();
    const draft = engine.copyTheme('theme.dark');
    expect(draft.mode).toBe('dark');
    expect(draft.id).not.toBe('theme.dark');
  });

  it('preview swaps :root live (mode + tokens) without registering or persisting', () => {
    const engine = new ThemeEngine();
    const target = recordingTarget();
    engine.applyTo(target);
    const draft = engine.copyTheme('theme.dark');
    draft.seeds['brand'] = '#ff0000';
    engine.preview(draft);

    expect(engine.mode()).toBe('dark'); // preview overrides the active mode
    expect(target.props['--sc-ref-brand-500']).toMatch(/^#[0-9a-f]{6}$/); // regenerated ramp written
    expect(engine.list('color').some((t) => t.id === draft.id)).toBe(false); // not registered
    // A real selection reverts the preview.
    engine.setColorTheme('theme.light');
    expect(engine.mode()).toBe('light');
  });

  it('saveTheme persists via the store, registers it as a user theme, and switches to it', async () => {
    const store = fakeStore();
    const engine = new ThemeEngine({ store });
    const draft = engine.createTheme();
    draft.name = 'Sunset';

    const id = await engine.saveTheme(draft);
    expect(store.saved.map((t) => t.id)).toEqual([id]);
    expect(engine.current().color).toBe(id);
    const summary = engine.list('color').find((t) => t.id === id);
    expect(summary?.provenance).toBe('user');
    expect(summary?.name).toBe('Sunset');
  });

  it('saveTheme throws without a configured store', async () => {
    const engine = new ThemeEngine();
    await expect(engine.saveTheme(engine.createTheme())).rejects.toThrow(/no theme store/);
  });

  it('saveTheme rolls back (unregisters + restores the prior selection) when the store rejects', async () => {
    const store = fakeStore();
    store.put = () => Promise.reject(new Error('network down'));
    const engine = new ThemeEngine({ store });
    const draft = engine.createTheme();

    await expect(engine.saveTheme(draft)).rejects.toThrow('network down');
    // The optimistic apply was undone: not registered, and the prior selection restored.
    expect(engine.list('color').some((t) => t.id === draft.id)).toBe(false);
    expect(engine.current().color).toBe('theme.light');
  });

  it('deleteTheme removes an owned theme via the store but refuses built-in/app themes', async () => {
    const store = fakeStore();
    const engine = new ThemeEngine({ store });
    const id = await engine.saveTheme(engine.createTheme());

    await expect(engine.deleteTheme('theme.dark')).rejects.toThrow(/not an owned theme/);

    await engine.deleteTheme(id);
    expect(store.deleted).toEqual([id]);
    expect(engine.list('color').some((t) => t.id === id)).toBe(false);
    expect(engine.current().color).toBe('theme.light'); // fell back to the default
  });

  it('deleteTheme leaves the theme present + active when the store rejects (no phantom delete, #90)', async () => {
    const store = fakeStore();
    const engine = new ThemeEngine({ store });
    const id = await engine.saveTheme(engine.createTheme()); // saved → registered → active
    expect(engine.current().color).toBe(id);

    store.delete = () => Promise.reject(new Error('network down'));
    await expect(engine.deleteTheme(id)).rejects.toThrow('network down');

    // Durable-first: a rejected delete mutates nothing — the theme is still listed AND still the active
    // selection, matching the server (which still holds it). The pre-fix code removed it optimistically
    // and switched away, leaving the UI phantom-deleted until a reload.
    expect(engine.list('color').some((t) => t.id === id)).toBe(true);
    expect(engine.current().color).toBe(id);
  });

  it('loadUserThemes registers stored themes as provenance user (never trusting the document)', async () => {
    const store = fakeStore();
    store.saved.push({
      id: 'mine',
      name: 'Mine',
      kind: 'color',
      mode: 'light',
      // A forged provenance in the document must be ignored — the store is the user tenancy.
      provenance: 'builtin',
      tokens: { ref: { seeds: { brand: '#3b82f6' } } },
    });
    const engine = new ThemeEngine({ store });
    await engine.loadUserThemes();
    expect(engine.list('color').find((t) => t.id === 'mine')?.provenance).toBe('user');
  });

  it('validateDraft flags a low-contrast pair as a non-blocking warning', () => {
    const engine = new ThemeEngine();
    const draft = engine.copyTheme('theme.light');
    // Force near-white text on the (light) background — well below AA.
    draft.semantic['--sc-color-text'] = '#f2f2f2';
    const result = engine.validateDraft(draft);
    expect(result.ok).toBe(true); // contrast is a warning, not an error
    expect(result.errors).toEqual([]);
    expect(result.warnings.some((w) => w.includes('body text'))).toBe(true);
  });

  it('validateDraft passes a normal copied theme with no warnings or errors', () => {
    const engine = new ThemeEngine();
    const result = engine.validateDraft(engine.copyTheme('theme.dark'));
    expect(result).toEqual({ ok: true, warnings: [], errors: [] });
  });
});

describe('ThemeEngine: token names and values are a security boundary (#310)', () => {
  // Measured before the fix: this value broke out of AntD's generated <style> rule.
  const HOSTILE = 'red;}body{display:none}.x{color:red';
  const hostileColor = (where: 'semantic' | 'component' | 'series' | 'name'): ThemeDefinition => ({
    id: `theme.hostile-${where}`,
    kind: 'color',
    mode: 'light',
    tokens:
      where === 'series'
        ? { series: [HOSTILE] }
        : where === 'name'
          ? { semantic: { ['--sc-color-text;x' as `--sc-${string}`]: '#000000' } }
          : { [where]: { '--sc-color-text': HOSTILE } },
  });

  for (const where of ['semantic', 'component', 'series', 'name'] as const) {
    it(`a color theme with a hostile ${where} is skipped at registration and never reaches :root`, () => {
      const engine = new ThemeEngine();
      const target = recordingTarget();
      engine.applyTo(target);
      const theme = hostileColor(where);
      const skipped = engine.registerThemes([theme]);
      expect(skipped.map((s) => s.id)).toEqual([theme.id]);
      // The reason names the position, never the hostile value.
      expect(skipped[0]?.reason).not.toContain('display:none');
      engine.setColorTheme(theme.id); // unknown id: falls back
      expect(Object.values(target.props).some((v) => v.includes('display:none'))).toBe(false);
      expect(Object.values(engine.tokens()).some((v) => v.includes(';'))).toBe(false);
    });
  }

  it('a density theme with a hostile value is skipped', () => {
    const engine = new ThemeEngine();
    const skipped = engine.registerThemes([
      { id: 'density.hostile', kind: 'density', tokens: { '--sc-row-height': '28px;color:red' } },
    ]);
    expect(skipped.map((s) => s.id)).toEqual(['density.hostile']);
  });

  it('a valid app theme with references and every colour form still registers', () => {
    const engine = new ThemeEngine();
    const skipped = engine.registerThemes([
      {
        id: 'theme.ok',
        kind: 'color',
        mode: 'dark',
        tokens: {
          series: ['#4096ff', 'rgb(1 2 3 / 0.5)'],
          semantic: {
            '--sc-color-text': 'rgba(255,255,255,.85)',
            '--sc-color-primary': '#1668dc',
          },
          component: { '--sc-table-row-hover-bg': 'var(--sc-color-selected)' },
        },
      },
    ]);
    expect(skipped).toEqual([]);
  });

  it('an editor draft with a hostile value is not previewed and cannot be saved', async () => {
    const put = vi.fn(() => Promise.resolve());
    const store = {
      list: vi.fn(() => Promise.resolve([])),
      put,
      delete: vi.fn(() => Promise.resolve()),
    } as unknown as ThemeStore;
    const engine = new ThemeEngine({ store });
    const target = recordingTarget();
    engine.applyTo(target);
    const draft = engine.createTheme();
    const before = { ...target.props };
    const hostile = { ...draft, semantic: { ...draft.semantic, '--sc-color-text': HOSTILE } };
    expect(engine.preview(hostile)).toBe(false);
    expect(target.props).toEqual(before);
    expect(engine.validateDraft(hostile).ok).toBe(false);
    await expect(engine.saveTheme(hostile)).rejects.toThrow(/invalid theme/);
    expect(put).not.toHaveBeenCalled();
    // A hostile seed NAME would become part of the ramp token names.
    const badSeed = { ...draft, seeds: { 'x;y': '#123456' } };
    expect(engine.preview(badSeed)).toBe(false);
    expect(engine.validateDraft(badSeed).ok).toBe(false);
    // A valid edit still previews.
    expect(
      engine.preview({ ...draft, semantic: { ...draft.semantic, '--sc-color-text': '#111111' } })
    ).toBe(true);
  });
});

describe('ThemeEngine: the #310 rule never throws, and holds for every resolved token', () => {
  const resolvedOk = (engine: ThemeEngine): void => {
    for (const [name, value] of Object.entries(engine.tokens())) {
      expect(
        isTokenValue('color', value) || isTokenValue('density', value),
        `${name}=${value}`
      ).toBe(true);
    }
  };

  it('the built-in themes pass the rule (the base case of the induction)', () => {
    expect(new ThemeEngine().registerThemes(BUILTIN_THEMES)).toEqual([]);
  });

  it('every resolved token of every built-in pair obeys the rule', () => {
    const engine = new ThemeEngine();
    for (const color of engine.list('color')) {
      for (const density of engine.list('density')) {
        engine.setColorTheme(color.id);
        engine.setDensity(density.id);
        resolvedOk(engine);
      }
    }
  });

  it('a malformed saved theme is skipped, not thrown, and the rest of the batch still registers', async () => {
    const store = {
      list: vi.fn(() =>
        Promise.resolve([
          {
            id: 'user.num',
            kind: 'color',
            mode: 'light',
            tokens: { semantic: { '--sc-color-text': 7 } },
          },
          { id: 'user.notokens', kind: 'color', mode: 'light' },
          {
            id: 'user.hostile',
            kind: 'color',
            mode: 'light',
            tokens: { semantic: { '--sc-color-text': 'red;x:y' } },
          },
          {
            id: 'user.ok',
            kind: 'color',
            mode: 'light',
            tokens: { semantic: { '--sc-color-text': '#101010' } },
          },
        ])
      ),
      put: vi.fn(() => Promise.resolve()),
      delete: vi.fn(() => Promise.resolve()),
    } as unknown as ThemeStore;
    const engine = new ThemeEngine({ store });
    const skipped = await engine.loadUserThemes();
    expect(skipped.map((s) => s.id).sort()).toEqual(['user.hostile', 'user.notokens', 'user.num']);
    expect(engine.list('color').map((t) => t.id)).toContain('user.ok');
    resolvedOk(engine);
  });

  it('validateDraft and preview never throw, whatever the draft holds', () => {
    const engine = new ThemeEngine();
    const draft = engine.createTheme();
    const odd = [
      { ...draft, semantic: { ...draft.semantic, '--sc-color-text': '' } },
      { ...draft, semantic: { ...draft.semantic, '--sc-color-bg-base': '' } },
      { ...draft, seeds: { brand: '#12345678' } },
      { ...draft, seeds: { brand: 'red' } },
      { ...draft, seeds: { 'x;y': '#123456' } },
      { ...draft, semantic: { ...draft.semantic, '--sc-color-text': 7 as unknown as string } },
      { ...draft, semantic: null as unknown as typeof draft.semantic },
    ];
    for (const d of odd) {
      expect(() => engine.validateDraft(d)).not.toThrow();
      expect(() => engine.preview(d)).not.toThrow();
    }
    // An empty anchor is not a syntax error; its contrast advisory is skipped, not thrown.
    expect(engine.validateDraft(odd[0] as typeof draft).ok).toBe(true);
    expect(engine.validateDraft(odd[2] as typeof draft).ok).toBe(false);
  });
});
