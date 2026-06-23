import { describe, expect, it } from 'vitest';

import { DENSITY_COMPACT, THEME_DARK, THEME_LIGHT } from './built-in-themes.js';
import { flattenTokens, mergeTokens, resolveTokens } from './resolve.js';
import type { TokenMap } from './tokens.js';

describe('mergeTokens', () => {
  it('expands the series palette and merges all tiers + density (var() chains preserved)', () => {
    const merged = mergeTokens(THEME_LIGHT, DENSITY_COMPACT);
    expect(merged['--sc-ref-series-1']).toBe('#1677ff');
    expect(merged['--sc-ref-series-10']).toBe('#a0d911');
    expect(merged['--sc-color-bg-base']).toBe('#f5f5f5'); // anchor: literal value
    expect(merged['--sc-table-header-bg']).toBe('var(--sc-color-bg-base)'); // component alias, not flattened
    expect(merged['--sc-row-height']).toBe('22px'); // density merged in
  });
});

describe('flattenTokens', () => {
  it('resolves multi-tier var() chains to concrete values', () => {
    const raw: TokenMap = {
      '--sc-ref-positive-600': '#1ea672',
      '--sc-color-positive': 'var(--sc-ref-positive-600)',
      '--sc-up': 'var(--sc-color-positive)',
      '--sc-grid-up': 'var(--sc-up)',
    };
    const out = flattenTokens(raw);
    expect(out['--sc-grid-up']).toBe('#1ea672'); // component → semantic → semantic → ref
  });

  it('substitutes var() inside a composite value', () => {
    const out = flattenTokens({
      '--sc-color-border': '#dde3ea',
      '--sc-grid-outline': '1px solid var(--sc-color-border)',
    });
    expect(out['--sc-grid-outline']).toBe('1px solid #dde3ea');
  });

  it('throws on a reference cycle', () => {
    expect(() => flattenTokens({ '--sc-a': 'var(--sc-b)', '--sc-b': 'var(--sc-a)' })).toThrow(
      /cycle/
    );
  });

  it('resolves a diamond (one token referenced by two others) without a false cycle', () => {
    const out = flattenTokens({
      '--sc-base': '#ffffff',
      '--sc-a': 'var(--sc-base)',
      '--sc-b': 'var(--sc-base)',
    });
    expect(out['--sc-a']).toBe('#ffffff');
    expect(out['--sc-b']).toBe('#ffffff');
  });

  it('resolves a dangling reference to empty string', () => {
    expect(flattenTokens({ '--sc-x': 'var(--sc-missing)' })['--sc-x']).toBe('');
  });
});

describe('resolveTokens (built-in themes)', () => {
  it('flattens the dark theme: anchors literal, components alias through to a hex', () => {
    const dark = resolveTokens(THEME_DARK, DENSITY_COMPACT);
    expect(dark['--sc-color-bg-base']).toBe('#141414');
    expect(dark['--sc-color-text']).toBe('rgba(255, 255, 255, 0.85)');
    expect(dark['--sc-up']).toBe('#49aa19'); // --sc-up → --sc-color-success (dark)
    expect(dark['--sc-grid-up']).toBe('#49aa19'); // --sc-grid-up → --sc-up → success
    expect(dark['--sc-table-header-bg']).toBe('#141414'); // → --sc-color-bg-base
  });

  it('light and dark differ by anchor values + series (single-mode entries)', () => {
    const light = resolveTokens(THEME_LIGHT, DENSITY_COMPACT);
    const dark = resolveTokens(THEME_DARK, DENSITY_COMPACT);
    expect(light['--sc-color-bg-base']).toBe('#f5f5f5');
    expect(dark['--sc-color-bg-base']).toBe('#141414');
    expect(light['--sc-ref-series-1']).toBe('#1677ff');
    expect(dark['--sc-ref-series-1']).toBe('#4096ff'); // brightened for dark
  });
});
