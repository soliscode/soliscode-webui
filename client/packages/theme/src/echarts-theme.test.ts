import { describe, expect, it } from 'vitest';

import {
  DENSITY_COMPACT,
  DENSITY_NORMAL,
  DENSITY_SPACIOUS,
  THEME_DARK,
  THEME_LIGHT,
} from './built-in-themes.js';
import { chartUpDownColors, deriveEChartsTheme } from './echarts-theme.js';
import { UI_FONT_FAMILY } from './ui-font.js';
import { resolveTokens } from './resolve.js';

describe('deriveEChartsTheme', () => {
  const theme = deriveEChartsTheme(resolveTokens(THEME_LIGHT, DENSITY_NORMAL));

  it('maps background, text, and the 10-colour series palette from resolved tokens', () => {
    expect(theme.backgroundColor).toBe('transparent'); // panel bg shows through (ADR-0020)
    expect(theme.textStyle.color).toBe('rgba(0, 0, 0, 0.88)'); // --sc-color-text (light)
    expect(theme.color).toEqual([
      '#1677ff',
      '#52c41a',
      '#faad14',
      '#ff4d4f',
      '#722ed1',
      '#13c2c2',
      '#eb2f96',
      '#fa8c16',
      '#2f54eb',
      '#a0d911',
    ]);
  });

  it('derives axis/grid colours and candlestick up/down', () => {
    expect(theme.categoryAxis.splitLine.lineStyle.color).toBe('#f0f0f0'); // --sc-chart-gridline → border-subtle
    expect(theme.candlestick.itemStyle.color).toBe('#52c41a'); // up → --sc-color-success (light)
    expect(theme.candlestick.itemStyle.color0).toBe('#ff4d4f'); // down → --sc-color-error (light)
  });

  it('styles the gauge dial label from the theme, per density and per colour scheme (#132)', () => {
    // ECharts themes are keyed by series TYPE — this entry is the ONLY seam a canvas-drawn label
    // has to the active theme, since the chart option builder takes no theme argument. Without it
    // the label keeps ECharts' own defaults: wrong colour in dark mode, and wrong SIZE, which
    // feeds the dial's clearance and truncation geometry.
    expect(theme.gauge.title.color).toBe(theme.legend.textStyle.color); // the muted text anchor
    expect(theme.gauge.title.fontSize).toBe(13); // normal density --sc-font-size

    // Density moves the size with everything else…
    expect(
      deriveEChartsTheme(resolveTokens(THEME_LIGHT, DENSITY_COMPACT)).gauge.title.fontSize
    ).toBe(12);
    expect(
      deriveEChartsTheme(resolveTokens(THEME_LIGHT, DENSITY_SPACIOUS)).gauge.title.fontSize
    ).toBe(14);

    // …and the dark palette supplies its own colour (never the light one carried over).
    const dark = deriveEChartsTheme(resolveTokens(THEME_DARK, DENSITY_NORMAL));
    expect(dark.gauge.title.color).not.toBe(theme.gauge.title.color);
    expect(dark.gauge.title.color).toBe(dark.legend.textStyle.color);
  });

  /**
   * Canvas text cannot inherit the document font (#225): ECharts draws labels onto a canvas, which
   * takes no part in the CSS cascade, so the family the ThemeEngine puts on the document root reaches
   * every DOM surface and no chart label. Omitting it left charts as the one surface in a foreign font
   * — and invisible to any computed-style check, because there is no element to compute.
   */
  it('states the UI font for canvas text, which cannot inherit it (#225)', () => {
    const theme = deriveEChartsTheme({});
    expect(theme.textStyle.fontFamily).toBe(UI_FONT_FAMILY);
    // The narrower overrides must not drop it: they set colour only, so the theme-wide default stands.
    expect(theme.legend.textStyle).not.toHaveProperty('fontFamily');
    expect(theme.tooltip.textStyle).not.toHaveProperty('fontFamily');
  });

  it('falls back to safe defaults for an empty token map (chart still renders)', () => {
    const fallback = deriveEChartsTheme({});
    expect(fallback.backgroundColor).toBe('transparent');
    expect(fallback.color.length).toBeGreaterThan(0); // a default palette
    expect(fallback.textStyle.color).toMatch(/^#/);
    expect(fallback.gauge.title.fontSize).toBe(13); // a usable size even with no tokens at all
  });

  it('chartUpDownColors resolves the same bullish/bearish colours the candlestick uses (issue #55)', () => {
    const resolved = resolveTokens(THEME_LIGHT, DENSITY_NORMAL);
    const colors = chartUpDownColors(resolved);
    expect(colors).toEqual({ up: '#52c41a', down: '#ff4d4f' });
    // The candlestick's itemStyle uses the same source, so a volume bar tinted with these matches its candle.
    expect(theme.candlestick.itemStyle.color).toBe(colors.up);
    expect(theme.candlestick.itemStyle.color0).toBe(colors.down);
  });

  it('chartUpDownColors falls back to safe defaults for an empty token map', () => {
    expect(chartUpDownColors({})).toEqual({ up: '#1ea672', down: '#dc2626' });
  });
});
