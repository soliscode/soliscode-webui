import { describe, expect, it } from 'vitest';

import { DENSITY_NORMAL, THEME_LIGHT } from './built-in-themes.js';
import { deriveEChartsTheme } from './echarts-theme.js';
import { resolveTokens } from './resolve.js';

describe('deriveEChartsTheme', () => {
  const theme = deriveEChartsTheme(resolveTokens(THEME_LIGHT, DENSITY_NORMAL));

  it('maps background, text, and the series palette from resolved tokens', () => {
    expect(theme.backgroundColor).toBe('#f7f9fb'); // --sc-color-bg → neutral-50
    expect(theme.textStyle.color).toBe('#171b21'); // --sc-color-text → neutral-900
    expect(theme.color).toEqual(['#3b82f6', '#26c281', '#e8a33d', '#a855f7', '#ec4899', '#14b8a6']);
  });

  it('derives axis/grid colours and candlestick up/down', () => {
    expect(theme.categoryAxis.splitLine.lineStyle.color).toBe('#dde3ea'); // --sc-chart-grid → border
    expect(theme.candlestick.itemStyle.color).toBe('#1ea672'); // up (light positive-600)
    expect(theme.candlestick.itemStyle.color0).toBe('#dc2626'); // down (light negative-600)
  });

  it('falls back to safe defaults for an empty token map (chart still renders)', () => {
    const fallback = deriveEChartsTheme({});
    expect(fallback.backgroundColor).toBe('transparent');
    expect(fallback.color.length).toBeGreaterThan(0); // a default palette
    expect(fallback.textStyle.color).toMatch(/^#/);
  });
});
