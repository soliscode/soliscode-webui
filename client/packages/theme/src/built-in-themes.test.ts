import { describe, expect, it } from 'vitest';

import {
  BUILTIN_THEMES,
  THEME_DARK,
  THEME_LIGHT,
  DENSITY_COMPACT,
  DENSITY_NORMAL,
  DENSITY_SPACIOUS,
} from './built-in-themes.js';
import type { ColorThemeDefinition } from './tokens.js';

/** Extract the `--sc-*` names referenced by `var(--sc-…)` in a token value. */
function refsIn(value: string): string[] {
  return [...value.matchAll(/var\((--sc-[a-z0-9-]+)\)/g)].map((m) => m[1] ?? '');
}

describe('built-in themes', () => {
  it('ships a light + dark color theme and three density themes', () => {
    const colors = BUILTIN_THEMES.filter((t) => t.kind === 'color');
    const densities = BUILTIN_THEMES.filter((t) => t.kind === 'density');
    expect(colors.map((t) => t.id)).toEqual(['theme.light', 'theme.dark']);
    expect(densities.map((t) => t.id)).toEqual([
      'density.compact',
      'density.normal',
      'density.spacious',
    ]);
    expect(THEME_LIGHT.mode).toBe('light');
    expect(THEME_DARK.mode).toBe('dark');
  });

  it('set semantic anchors (literal) + component aliases + a 10-colour series, no seed ramps', () => {
    for (const t of [THEME_LIGHT, THEME_DARK]) {
      expect(t.tokens.ref).toBeUndefined(); // anchors are literal; seeds are the optional Tier-0 path
      expect(t.tokens.series).toHaveLength(10);
      // Tier-1 anchors carry literal values (hex / rgba), not var() refs.
      expect(t.tokens.semantic?.['--sc-color-bg-base']).toMatch(/^(#|rgba)/);
      expect(t.tokens.semantic?.['--sc-color-text']).toMatch(/^(#|rgba)/);
      // Tier-2 components alias an anchor; finance domain tokens retained.
      expect(t.tokens.component?.['--sc-table-header-bg']).toMatch(/^var\(/);
      expect(t.tokens.component?.['--sc-up']).toBe('var(--sc-color-success)');
      expect(t.tokens.component?.['--sc-grid-up']).toBeDefined();
    }
  });

  it('density themes are flat density-axis tokens only (no colour tokens)', () => {
    for (const d of [DENSITY_COMPACT, DENSITY_NORMAL, DENSITY_SPACIOUS]) {
      expect(d.tokens['--sc-row-height']).toBeDefined();
      const keys = Object.keys(d.tokens);
      expect(keys.every((k) => !k.startsWith('--sc-color') && !k.startsWith('--sc-ref'))).toBe(
        true
      );
    }
  });

  it('the two axes never define the same token (partition rule, theme-engine.md)', () => {
    const colorKeys = new Set<string>();
    for (const t of [THEME_LIGHT, THEME_DARK]) {
      Object.keys({
        ...(t.tokens.ref?.ramps ?? {}),
        ...t.tokens.semantic,
        ...t.tokens.component,
      }).forEach((k) => colorKeys.add(k));
    }
    const densityKeys = [DENSITY_COMPACT, DENSITY_NORMAL, DENSITY_SPACIOUS].flatMap((d) =>
      Object.keys(d.tokens)
    );
    expect(densityKeys.some((k) => colorKeys.has(k))).toBe(false);
  });

  it('every var() reference resolves to a token defined in the same theme (no dangling refs)', () => {
    const check = (theme: ColorThemeDefinition): void => {
      const series = theme.tokens.series ?? [];
      const defined = new Set<string>([
        ...Object.keys(theme.tokens.ref?.ramps ?? {}),
        ...Object.keys(theme.tokens.semantic ?? {}),
        ...Object.keys(theme.tokens.component ?? {}),
        ...series.map((_, i) => `--sc-ref-series-${String(i + 1)}`),
      ]);
      const values = [
        ...Object.values(theme.tokens.semantic ?? {}),
        ...Object.values(theme.tokens.component ?? {}),
      ];
      for (const v of values) {
        for (const ref of refsIn(v)) {
          expect(defined.has(ref), `${ref} (in ${theme.id})`).toBe(true);
        }
      }
    };
    check(THEME_LIGHT);
    check(THEME_DARK);
  });
});
