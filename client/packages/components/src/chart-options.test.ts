import { describe, expect, it } from 'vitest';

import type { ChartViewConfig } from './chart-config.js';
import {
  buildChartOption,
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
    expect(option.yAxis).toEqual({ type: 'value', scale: true });
    expect(option.tooltip).toMatchObject({ trigger: 'axis', axisPointer: { type: 'cross' } });
    expect(option.dataZoom).toEqual([{ type: 'inside' }, { type: 'slider' }]);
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
    expect(option.legend).toEqual({ type: 'scroll' }); // no `data` → ECharts auto-derives it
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
