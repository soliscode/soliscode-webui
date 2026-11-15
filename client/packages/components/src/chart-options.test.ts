import { describe, expect, it } from 'vitest';

import type { ChartViewConfig } from './chart-config.js';
import {
  buildChartOption,
  gaugeLabelPatch,
  gaugeLabelWidth,
  GAUGE_SERIES_ID,
  nameValueTooltip,
  PIE_SERIES_ID,
  buildSeries,
  registerChartType,
  type ChartSeriesBuilder,
} from './chart-options.js';

function config(
  partial: Partial<ChartViewConfig> & Pick<ChartViewConfig, 'chartType'>
): ChartViewConfig {
  return {
    series: [],
    xAxis: { column: 'ts', type: 'time' },
    historyDepth: 100,
    ...partial,
  };
}

/** ECharts series options are a broad union; project to the fields the builders set. */
function series(option: ReturnType<typeof buildChartOption>): Record<string, unknown>[] {
  return (option.series ?? []) as Record<string, unknown>[];
}

describe('buildChartOption', () => {
  it('builds a line option with one disabled-animation series skeleton per bound column', () => {
    const option = buildChartOption(
      config({
        chartType: 'line',
        series: [
          { id: 's1', column: 'bid' },
          { id: 's2', name: 'Ask', column: 'ask', color: '#abc' },
        ],
      })
    );

    expect(option.animation).toBe(false);
    expect(option.xAxis).toEqual({ type: 'time' });
    expect(option.yAxis).toEqual([{ type: 'value', scale: true }]);
    expect(option.tooltip).toMatchObject({ trigger: 'axis', axisPointer: { type: 'cross' } });
    // Explicit slider geometry (#112/#117): the default-bottom legend owns 0..26, so the
    // slider band sits above it at 34..50, below the contained axis labels.
    expect(option.dataZoom).toEqual([
      { type: 'inside' },
      { type: 'slider', bottom: 34, height: 16 },
    ]);
    expect(option.legend).toMatchObject({ data: ['s1', 'Ask'] });

    const s = series(option);
    expect(s).toHaveLength(2);
    expect(s[0]).toMatchObject({
      id: 's1',
      name: 's1',
      type: 'line',
      showSymbol: false,
      animation: false,
      data: [],
    });
    expect(s[0]).not.toHaveProperty('areaStyle');
    // A per-series color overrides the theme palette on both the marker and the stroke.
    expect(s[1]).toMatchObject({
      id: 's2',
      name: 'Ask',
      itemStyle: { color: '#abc' },
      lineStyle: { color: '#abc' },
    });
  });

  it('adds a fill for area and keeps the line type', () => {
    const s = series(
      buildChartOption(config({ chartType: 'area', series: [{ id: 'a', column: 'v' }] }))
    );
    expect(s[0]).toMatchObject({ type: 'line', areaStyle: {} });
  });

  it('builds bar series', () => {
    const s = series(
      buildChartOption(config({ chartType: 'bar', series: [{ id: 'b', column: 'qty' }] }))
    );
    expect(s[0]).toMatchObject({ id: 'b', type: 'bar', animation: false });
  });

  it('drops xy series with no column binding', () => {
    const s = series(
      buildChartOption(
        config({ chartType: 'line', series: [{ id: 'ok', column: 'v' }, { id: 'bad' }] })
      )
    );
    expect(s.map((x) => x['id'])).toEqual(['ok']);
  });

  it('uses a category x-axis (no scale) for category charts', () => {
    const option = buildChartOption(
      config({
        chartType: 'bar',
        xAxis: { column: 'sym', type: 'category' },
        series: [{ id: 'b', column: 'q' }],
      })
    );
    expect(option.xAxis).toEqual({ type: 'category' });
  });

  it('supports registered per-series chart types and throws for unknown ones', () => {
    const builder: ChartSeriesBuilder = (_template, instance) => ({
      id: instance.id,
      name: instance.name,
      type: 'line',
      data: [],
    });
    registerChartType('spark', builder);
    const opt = buildChartOption({
      ...config({ chartType: 'spark' as never }),
      series: [{ id: 'z', column: 'v' }],
    });
    expect(series(opt)[0]).toMatchObject({ id: 'z', name: 'z' });

    expect(() =>
      buildChartOption(
        config({ chartType: 'mystery' as never, series: [{ id: 's', column: 'v' }] })
      )
    ).toThrow(/mystery/);
  });

  it('carries no series and no fixed legend data for a seriesKey (fan-out) view', () => {
    const option = buildChartOption(
      config({
        chartType: 'line',
        seriesKey: 'symbol',
        series: [{ id: 'px', column: 'price' }],
      })
    );
    expect(option.series).toEqual([]);
    // Pinned to its band (the #117 bottom default) with no `data` → ECharts auto-derives the names.
    // `right` alongside `left` would be dead config (ECharts box layout keeps one); the right
    // inset rides the padding.
    // The default-bottom legend band (#117) anchors bottom: 0 (exactly one vertical anchor).
    expect(option.legend).toEqual({ type: 'scroll', bottom: 0, left: 8, padding: [5, 8, 5, 5] });
  });

  it('legendPosition top restores the #112 geometry; the default bottom shifts the bands (#117)', () => {
    const base = { chartType: 'line' as const, series: [{ id: 's1', column: 'price' }] };
    const top = buildChartOption(config({ ...base, legendPosition: 'top' }));
    expect(top.legend).toMatchObject({ top: 0 });
    expect(top.grid).toMatchObject({ top: 34, bottom: 30 });
    expect(top.dataZoom).toEqual([{ type: 'inside' }, { type: 'slider', bottom: 8, height: 16 }]);

    const bottom = buildChartOption(config(base));
    expect(bottom.legend).toMatchObject({ bottom: 0 });
    expect((bottom.legend as { top?: number }).top).toBeUndefined();
    expect(bottom.grid).toMatchObject({ top: 12, bottom: 56 });
    expect(bottom.dataZoom).toEqual([
      { type: 'inside' },
      { type: 'slider', bottom: 34, height: 16 },
    ]);
  });

  it('gauge: a self-contained option — dial bounds, merge id, awaiting em-dash, no cartesian chrome (#123)', () => {
    const option = buildChartOption(
      config({
        chartType: 'gauge',
        gauge: {
          keyColumn: 'core',
          keyValue: 'total',
          column: 'percent',
          min: 0,
          max: 100,
          unit: '%',
        },
      })
    );
    expect(option.grid).toBeUndefined();
    expect(option.legend).toBeUndefined();
    expect(option.dataZoom).toBeUndefined();
    expect(option.xAxis).toBeUndefined();
    const s = series(option)[0] as {
      id?: string;
      type?: string;
      min?: number;
      max?: number;
      data?: unknown[];
      detail?: { formatter?: (v: number) => string };
    };
    expect(s.id).toBe(GAUGE_SERIES_ID);
    expect(s.type).toBe('gauge');
    expect(s.min).toBe(0);
    expect(s.max).toBe(100);
    // The NaN seed datum + formatter ARE the awaiting-value state (T16): em-dash until a value.
    expect(Number.isNaN(s.data?.[0])).toBe(true);
    expect(s.detail?.formatter?.(Number.NaN)).toBe('—');
    expect(s.detail?.formatter?.(42.35)).toBe('42.4%');
  });

  it('gauge: the builder emits only the UNLABELLED base — labelled geometry is runtime (#132)', () => {
    const option = buildChartOption(
      config({
        chartType: 'gauge',
        gauge: { keyColumn: 'core', keyValue: 'total', column: 'percent', min: 0, max: 100 },
        titlePosition: 'top',
      })
    );
    const s = series(option)[0] as { radius?: string; center?: string[]; title?: unknown };
    // The dial fills its region (the ECharts default 75% left 53px above the arc and 93px below).
    expect(s.radius).toBe('88%');
    // Centre is UNSHIFTED here even though titlePosition is 'top': whether the region actually has
    // a name is runtime state the builder cannot see, so it must not bake in a label's offset.
    expect(s.center).toEqual(['50%', '50%']);
  });

  it('gaugeLabelPatch shifts the centre AWAY from the labelled side and places the name', () => {
    expect(gaugeLabelPatch('bottom')).toEqual({
      center: ['50%', '46%'],
      title: { offsetCenter: [0, '80%'] },
    });
    expect(gaugeLabelPatch('top')).toEqual({
      center: ['50%', '56%'],
      title: { offsetCenter: [0, '-108%'] },
    });
    expect(gaugeLabelPatch(undefined)).toEqual(gaugeLabelPatch('bottom')); // default
  });

  it('gaugeLabelWidth bounds a BOTTOM name by the dial geometry, not the region width (#132)', () => {
    // A bottom label sits between the arc's endpoint tips, so its free span is ~1.4r — at 620x190
    // the region fraction (527px) would let a long name overprint the arc ends.
    expect(gaugeLabelWidth('bottom', 620, 190)).toBe(117);
    expect(gaugeLabelWidth('bottom', 620, 190)).toBeLessThan(0.85 * 620);
    // A top label clears the arc entirely, so the full region fraction really is free.
    expect(gaugeLabelWidth('top', 620, 190)).toBe(527);
    // Square-ish: the geometry bound and the region bound are close; the smaller still wins.
    expect(gaugeLabelWidth('bottom', 380, 390)).toBe(234);
  });

  it('pie: self-contained option — zero-sum off, name: value tooltip (no {d}), no cartesian chrome (#124)', () => {
    const option = buildChartOption(
      config({ chartType: 'pie', pie: { category: 'name', value: 'rssTotal', limit: 10 } })
    );
    expect(option.grid).toBeUndefined();
    expect(option.legend).toBeUndefined();
    expect(option.dataZoom).toBeUndefined();
    expect(option.xAxis).toBeUndefined();
    const s = series(option)[0] as {
      id?: string;
      type?: string;
      stillShowZeroSum?: boolean;
      data?: unknown[];
    };
    expect(s.id).toBe(PIE_SERIES_ID);
    expect(s.type).toBe('pie');
    // The ECharts default draws N EQUAL slices from all-zero data — a confident chart of nothing.
    expect(s.stillShowZeroSum).toBe(false);
    expect(s.data).toEqual([]);
    // {d} percentages are FORBIDDEN (top-N share would read as share of the whole — T18).
    const tooltip = option.tooltip as { formatter?: unknown };
    expect(tooltip.formatter).toBe(nameValueTooltip);
    expect(nameValueTooltip({ name: 'a', value: 5, percent: 50 } as never)).toBe('a: 5');
    expect(JSON.stringify(option)).not.toContain('{d}');
  });
});

describe('buildSeries', () => {
  it('builds one series from a template + instance, applying the instance color only', () => {
    const s = buildSeries(
      'line',
      { id: 'tmpl', column: 'price', color: '#templ' },
      {
        id: 'px:AAPL',
        name: 'AAPL',
        color: undefined, // dynamic fan-out lets the palette cycle; the template color is NOT applied
      }
    );
    expect(s).toMatchObject({ id: 'px:AAPL', name: 'AAPL', type: 'line', data: [] });
    expect(s).not.toHaveProperty('itemStyle');

    const colored = buildSeries(
      'line',
      { id: 'tmpl', column: 'price' },
      {
        id: 'a',
        name: 'A',
        color: '#123',
      }
    );
    expect(colored).toMatchObject({ itemStyle: { color: '#123' }, lineStyle: { color: '#123' } });
  });

  it('returns null when the template lacks the binding the type needs', () => {
    expect(buildSeries('line', { id: 'x' }, { id: 'x', name: 'x' })).toBeNull();
    expect(buildSeries('bar', { id: 'x' }, { id: 'x', name: 'x' })).toBeNull();
  });

  it('has no candlestick builder: candlestick moved to the finance pack (ADR-0045 D9)', () => {
    expect(() =>
      buildSeries('candlestick', { id: 'x', column: 'v' }, { id: 'x', name: 'x' })
    ).toThrow(/no builder registered for chart type "candlestick"/);
  });
});

describe('buildChartOption — x-axis kinds (T21, #137)', () => {
  const cfg = (type: 'time' | 'value' | 'category'): ChartViewConfig => ({
    chartType: 'line',
    series: [{ id: 's', column: 'y' }],
    xAxis: { column: 'x', type },
    historyDepth: 100,
  });

  it('passes each declared kind straight through to ECharts', () => {
    // Previously anything that was not `time` became `category`, so a numeric x silently got a
    // discrete axis and its points were laid out by index rather than by value.
    for (const type of ['time', 'value', 'category'] as const) {
      const option = buildChartOption(cfg(type)) as { xAxis?: { type?: string } };
      expect(option.xAxis?.type).toBe(type);
    }
  });
});
