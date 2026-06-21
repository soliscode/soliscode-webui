import { describe, expect, it } from 'vitest';

import { DENSITY_COMPACT, THEME_DARK, THEME_LIGHT } from './built-in-themes.js';
import { flattenTokens, mergeTokens, resolveTokens } from './resolve.js';
import type { TokenMap } from './tokens.js';

describe('mergeTokens', () => {
  it('expands the series palette and merges all tiers + density (var() chains preserved)', () => {
    const merged = mergeTokens(THEME_LIGHT, DENSITY_COMPACT);
    expect(merged['--sc-ref-series-1']).toBe('#3b82f6');
    expect(merged['--sc-ref-series-6']).toBe('#14b8a6');
    expect(merged['--sc-ref-neutral-50']).toBe('#f7f9fb'); // concrete ramp
    expect(merged['--sc-color-bg']).toBe('var(--sc-ref-neutral-50)'); // var chain, not yet flattened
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
  it('flattens the dark theme: bg → neutral-950, up → positive hex', () => {
    const dark = resolveTokens(THEME_DARK, DENSITY_COMPACT);
    expect(dark['--sc-color-bg']).toBe('#0f1318'); // neutral-950
    expect(dark['--sc-color-text']).toBe('#f7f9fb'); // neutral-50
    expect(dark['--sc-up']).toBe('#26c281'); // positive-500 (dark mapping)
    expect(dark['--sc-grid-up']).toBe('#26c281'); // component → --sc-up
  });

  it('light vs dark differ only by the semantic remap (same ramps)', () => {
    const light = resolveTokens(THEME_LIGHT, DENSITY_COMPACT);
    const dark = resolveTokens(THEME_DARK, DENSITY_COMPACT);
    expect(light['--sc-color-bg']).toBe('#f7f9fb'); // neutral-50
    expect(dark['--sc-color-bg']).toBe('#0f1318'); // neutral-950
    expect(light['--sc-ref-neutral-500']).toBe(dark['--sc-ref-neutral-500']); // shared ramp
  });
});
