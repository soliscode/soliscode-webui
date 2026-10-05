/**
 * ECharts theme derivation (theme-engine.md §ECharts derivation; charts.md §Theming T15). ECharts
 * can't read CSS `var()`, so the engine feeds it the **concrete resolved** token map and this maps
 * it to an ECharts theme object registered as `sc-active`: background/text, axis + grid colours, the
 * categorical series palette (`--sc-ref-series-*`), and up/down colours for candlesticks. Pure: a
 * `TokenMap` in, a plain theme object out — no ECharts import (the chart wrapper registers it).
 */
import type { ScVar, TokenMap } from './tokens.js';
import { UI_FONT_FAMILY } from './ui-font.js';

interface AxisStyle {
  axisLine: { lineStyle: { color: string } };
  axisTick: { lineStyle: { color: string } };
  axisLabel: { color: string };
  splitLine: { lineStyle: { color: string } };
}

export interface EChartsTheme {
  backgroundColor: string;
  /**
   * The theme-wide default text style. `fontFamily` is REQUIRED here because canvas text takes no part
   * in the CSS cascade (#225): the family the ThemeEngine writes to the document root reaches every DOM
   * surface and no chart label, so a chart that omits it renders in ECharts' own default font. Required
   * rather than optional so a future theme deriver cannot forget it.
   */
  textStyle: { color: string; fontFamily: string };
  /** The categorical series palette (ECharts cycles through it per series). */
  color: string[];
  categoryAxis: AxisStyle;
  valueAxis: AxisStyle;
  legend: { textStyle: { color: string } };
  tooltip: { backgroundColor: string; borderColor: string; textStyle: { color: string } };
  candlestick: {
    itemStyle: { color: string; color0: string; borderColor: string; borderColor0: string };
  };
  /**
   * The gauge dial's region NAME (#132, gauge.md T19). ECharts themes are keyed by series TYPE,
   * which is the ONLY seam a canvas-drawn label has to the active theme — the chart option builder
   * takes no theme argument. Without it the label inherits ECharts' own defaults (a fixed
   * secondary at 16px): wrong in dark mode, and wrong dimensionally too, since the size feeds the
   * dial's clearance and truncation geometry.
   */
  gauge: { title: { color: string; fontSize: number } };
}

/** First non-empty resolved value among `names`, else `fallback` (so a chart always renders). */
function pick(resolved: Readonly<TokenMap>, fallback: string, ...names: ScVar[]): string {
  for (const name of names) {
    const value = resolved[name];
    if (value !== undefined && value !== '') {
      return value;
    }
  }
  return fallback;
}

/**
 * The bullish/bearish chart colours (`--sc-up`/`--sc-down`, ADR-0020 `--sc-chart-up`/`--sc-chart-down`).
 * Shared by the candlestick's itemStyle and the candlestick volume bars' per-bar tint (issue #55), so
 * an up/down volume bar matches its candle. Exported so the chart wrapper can pass them to the volume
 * bar series (ECharts themes style by series *type*, not per-bar, so the bar can't get them via the theme).
 */
export function chartUpDownColors(resolved: Readonly<TokenMap>): { up: string; down: string } {
  return {
    up: pick(resolved, '#1ea672', '--sc-chart-up', '--sc-up'),
    down: pick(resolved, '#dc2626', '--sc-chart-down', '--sc-down'),
  };
}

/** Collect `--sc-ref-series-1..N` (contiguous) into the categorical palette. */
function seriesPalette(resolved: Readonly<TokenMap>): string[] {
  const out: string[] = [];
  for (let i = 1; ; i++) {
    const color = resolved[`--sc-ref-series-${String(i)}`];
    if (color === undefined || color === '') {
      break;
    }
    out.push(color);
  }
  return out;
}

export function deriveEChartsTheme(resolved: Readonly<TokenMap>): EChartsTheme {
  // Read the new ADR-0020 structural anchors first; old names kept as fallbacks during the transition.
  const text = pick(resolved, '#1f2937', '--sc-color-text');
  const upDown = chartUpDownColors(resolved);
  const muted = pick(resolved, '#6b7785', '--sc-color-text-secondary', '--sc-color-text-muted');
  const axis = pick(
    resolved,
    muted,
    '--sc-chart-axis-line',
    '--sc-chart-axis',
    '--sc-color-border'
  );
  const grid = pick(
    resolved,
    '#e5e7eb',
    '--sc-chart-gridline',
    '--sc-chart-grid',
    '--sc-color-border-subtle',
    '--sc-color-border'
  );
  const palette = seriesPalette(resolved);
  const axisStyle: AxisStyle = {
    axisLine: { lineStyle: { color: axis } },
    axisTick: { lineStyle: { color: axis } },
    axisLabel: { color: muted },
    splitLine: { lineStyle: { color: grid } },
  };
  return {
    backgroundColor: pick(resolved, 'transparent', '--sc-chart-bg'),
    // The font has to be stated here and cannot be inherited (#225): ECharts draws its axis, legend,
    // label and tooltip text onto a CANVAS, and a canvas glyph takes no part in the CSS cascade — the
    // `font-family` the engine puts on the document root cannot reach it. Without this the charts were
    // the one surface still rendering in a foreign font (ECharts' own default), which is invisible to
    // any computed-style check because there is no element to compute (MR review).
    //
    // `textStyle` is the theme-wide default, so every series and component inherits it within ECharts;
    // `legend` and `tooltip` below override only COLOUR, which leaves this family in place.
    textStyle: { color: text, fontFamily: UI_FONT_FAMILY },
    color: palette.length > 0 ? palette : ['#3b82f6', '#26c281', '#e8a33d', '#a855f7'],
    categoryAxis: axisStyle,
    valueAxis: axisStyle,
    legend: { textStyle: { color: muted } },
    tooltip: {
      backgroundColor: pick(
        resolved,
        '#ffffff',
        '--sc-chart-tooltip-bg',
        '--sc-color-bg-elevated',
        '--sc-color-bg-surface'
      ),
      borderColor: pick(resolved, grid, '--sc-color-border'),
      textStyle: { color: pick(resolved, text, '--sc-chart-tooltip-text', '--sc-color-text') },
    },
    candlestick: {
      itemStyle: {
        color: upDown.up,
        color0: upDown.down,
        borderColor: upDown.up,
        borderColor0: upDown.down,
      },
    },
    gauge: { title: { color: muted, fontSize: fontSize(resolved) } },
  };
}

/** The density axis' font size in px (`--sc-font-size`: 12/13/14) — ECharts needs a number. */
function fontSize(resolved: Readonly<TokenMap>): number {
  const raw = pick(resolved, '13px', '--sc-font-size');
  const parsed = Number.parseFloat(raw);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : 13;
}
