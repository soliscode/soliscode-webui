import { describe, expect, it } from 'vitest';

import type { ChartViewConfig } from './chart-config.js';
import {
  buildChartOption,
  gaugeLabelPatch,
  gaugeLabelWidth,
  GAUGE_SERIES_ID,
  PIE_SERIES_ID,
  buildSeries,
  buildVolumeSeries,
  registerChartType,
  volumeSeriesId,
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
    expect(option.yAxis).toEqual({ type: 'value', scale: true });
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

  it('builds candlestick series from the ohlc binding and ignores unbound series', () => {
    const s = series(
      buildChartOption(
        config({
          chartType: 'candlestick',
          series: [
            { id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' } },
            { id: 'orphan', column: 'v' }, // no ohlc → skipped on the candlestick path
          ],
        })
      )
    );
    expect(s).toHaveLength(1);
    expect(s[0]).toMatchObject({ id: 'c', type: 'candlestick', animation: false });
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

    // Top-mode dual-pane keeps the exact #112 geometry (the bottom-mode pins live in the
    // dual-grid test below).
    const candle = {
      chartType: 'candlestick' as const,
      series: [{ id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'v' }],
    };
    const topDual = buildChartOption(config({ ...candle, legendPosition: 'top' }));
    expect(topDual.grid).toEqual([
      { left: 50, right: 16, top: 34, height: '54%' },
      { left: 50, right: 16, top: '72%', bottom: 52 },
    ]);
    expect(topDual.dataZoom).toEqual([
      { type: 'inside', xAxisIndex: [0, 1] },
      { type: 'slider', xAxisIndex: [0, 1], bottom: 8, height: 16 },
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

  it('pie: self-contained option — zero-sum off, {b}:{c} tooltip (no {d}), no cartesian chrome (#124)', () => {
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
    const tooltip = option.tooltip as { formatter?: string };
    expect(tooltip.formatter).toBe('{b}: {c}');
    expect(JSON.stringify(option)).not.toContain('{d}');
  });

  it('keeps a single grid for a candlestick with no volume', () => {
    const option = buildChartOption(
      config({
        chartType: 'candlestick',
        series: [{ id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' } }],
      })
    );
    expect(Array.isArray(option.grid)).toBe(false);
    expect(option.xAxis).toEqual({ type: 'time' });
    expect(option.series).toHaveLength(1);
    expect(option).not.toHaveProperty('axisPointer');
  });

  it('sets up the dual-grid volume pane for a single-key seriesKey candlestick with volume (#55)', () => {
    const option = buildChartOption(
      config({
        chartType: 'candlestick',
        seriesKey: 'symbol',
        seriesCap: 1, // single-key fan-out → one volume pane; a multi-key fan-out suppresses volume
        series: [{ id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' }],
      })
    );
    // The volume pane (two grids/axes + shared zoom) is set up even though the initial series list is
    // empty — the fanned candle + paired volume series are registered at runtime for the one key.
    expect(option.grid).toHaveLength(2);
    expect(option.xAxis).toHaveLength(2);
    expect(series(option)).toHaveLength(0);
    expect(option.legend).toMatchObject({ type: 'scroll' }); // dynamic legend, no fixed data
  });

  it('suppresses the volume pane for a multi-key seriesKey candlestick (overlap; issue #55)', () => {
    const option = buildChartOption(
      config({
        chartType: 'candlestick',
        seriesKey: 'symbol', // default cap (>1) ⇒ many keys' volume bars would overlap → no volume
        series: [{ id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' }],
      })
    );
    expect(Array.isArray(option.grid)).toBe(false); // single grid — no volume pane
  });

  it('renders only the first candle template’s volume when several declare it (issue #55)', () => {
    const option = buildChartOption(
      config({
        chartType: 'candlestick',
        series: [
          { id: 'a', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'va' },
          { id: 'b', ohlc: { open: 'o2', high: 'h2', low: 'l2', close: 'c2' }, volume: 'vb' },
        ],
      })
    );
    const volIds = series(option)
      .map((s) => s['id'])
      .filter((id) => id === volumeSeriesId('a') || id === volumeSeriesId('b'));
    expect(volIds).toEqual([volumeSeriesId('a')]); // only the first template's volume bar
  });

  it('builds a dual-grid layout with a paired volume bar for a candlestick with volume', () => {
    const option = buildChartOption(
      config({
        chartType: 'candlestick',
        series: [{ id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' }],
      })
    );

    // Two grids / x-axes / y-axes; the volume pane is grid 1.
    expect(option.grid).toHaveLength(2);
    expect(option.xAxis).toHaveLength(2);
    expect(option.yAxis).toHaveLength(2);
    expect((option.xAxis as Record<string, unknown>[])[0]).toMatchObject({
      gridIndex: 0,
      axisLabel: { show: false },
    });
    // Zoom + crosshair span both panes.
    expect(option.dataZoom).toEqual([
      { type: 'inside', xAxisIndex: [0, 1] },
      { type: 'slider', xAxisIndex: [0, 1], bottom: 34, height: 16 },
    ]);
    // The dual-pane band stack in the default bottom mode: the volume pane's re-derived anchor
    // (66%) is the riskiest #117 geometry — pin it exactly.
    expect(option.grid).toEqual([
      { left: 50, right: 16, top: 12, height: '54%' },
      { left: 50, right: 16, top: '66%', bottom: 78 },
    ]);
    expect(option.axisPointer).toEqual({ link: [{ xAxisIndex: 'all' }] });

    const s = series(option);
    expect(s).toHaveLength(2);
    expect(s[0]).toMatchObject({ id: 'c', type: 'candlestick' });
    expect(s[0]).not.toHaveProperty('xAxisIndex'); // candlestick stays on the default (grid 0)
    expect(s[1]).toMatchObject({
      id: volumeSeriesId('c'),
      name: 'c Vol',
      type: 'bar',
      xAxisIndex: 1,
      yAxisIndex: 1,
    });
    expect(option.legend).toMatchObject({ data: ['c', 'c Vol'] });
  });

  it('tints volume bars up/down from the direction dimension when a volume tint is given (issue #55)', () => {
    const option = buildChartOption(
      config({
        chartType: 'candlestick',
        series: [{ id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' }],
      }),
      { up: '#00ff00', down: '#ff0000' }
    );
    const vol = series(option).find((s) => s['id'] === volumeSeriesId('c')) as
      | { itemStyle?: { color?: (params: { value?: unknown }) => string } }
      | undefined;
    const color = vol?.itemStyle?.color;
    expect(typeof color).toBe('function');
    expect(color?.({ value: [1, 99, 1] })).toBe('#00ff00'); // up bar (dir 1)
    expect(color?.({ value: [2, 40, 0] })).toBe('#ff0000'); // down bar (dir 0)
  });

  it('omits the volume itemStyle without a tint (theme default bar colour)', () => {
    const option = buildChartOption(
      config({
        chartType: 'candlestick',
        series: [{ id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' }],
      })
    );
    const vol = series(option).find((s) => s['id'] === volumeSeriesId('c'));
    expect(vol).not.toHaveProperty('itemStyle');
  });

  it('builds no volume bar for a candlestick template with volume but no ohlc (issue #55)', () => {
    const option = buildChartOption(
      config({ chartType: 'candlestick', series: [{ id: 'c', volume: 'vol' }] }) // volume, no ohlc
    );
    // No candle (no ohlc) ⇒ no paired volume bar, and no dual-grid volume pane.
    expect(series(option).some((s) => s['id'] === volumeSeriesId('c'))).toBe(false);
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
    expect(buildSeries('candlestick', { id: 'x', column: 'v' }, { id: 'x', name: 'x' })).toBeNull();
  });
});

describe('volumeSeriesId', () => {
  it('namespaces the volume id so it cannot collide with a fanned candle id (raw data value)', () => {
    // The seriesKey fan-out uses raw values as candle ids. A plain `${id}::vol` suffix would let a value
    // literally `AAA::vol` collide with key `AAA`'s volume series. The namespaced id can't be a value.
    const candleA = 'AAA';
    const volA = volumeSeriesId(candleA);
    expect(volA).not.toBe(candleA);
    // A candle id equal to another key's would-be suffixed volume string is still distinct from its id.
    expect(volumeSeriesId('AAA::vol')).not.toBe(volA);
    // Distinct base ids yield distinct, injective volume ids.
    expect(volumeSeriesId('AAA')).not.toBe(volumeSeriesId('BBB'));
  });
});

describe('buildVolumeSeries', () => {
  it('builds a volume bar on the volume pane with the paired volume id', () => {
    const s = buildVolumeSeries(
      { id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' },
      { id: 'c', name: 'Candle' }
    );
    expect(s).toMatchObject({
      id: volumeSeriesId('c'),
      name: 'Candle Vol',
      type: 'bar',
      xAxisIndex: 1,
      yAxisIndex: 1,
      animation: false,
    });
  });

  it('returns null when the template declares no volume', () => {
    expect(
      buildVolumeSeries(
        { id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' } },
        { id: 'c', name: 'c' }
      )
    ).toBeNull();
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
