/**
 * Pure ECharts option builders for {@link SolisChart} (components/frontend/charts.md §Internal
 * design). A {@link ChartViewConfig} maps to a base ECharts option — grid, axes, tooltip/crosshair,
 * dataZoom, legend, and per-`chartType` series **skeletons** (empty `data`); the streaming flush
 * fills each series' `data` by id (chart-stream.ts). Kept free of the ECharts runtime (type-only
 * imports) so the option shape is snapshot-testable without a canvas; the React wrapper owns
 * `echarts.init`/`use`.
 *
 * `registerChartType` is the Phase-2 extension point (charts.md public interface): a builder turns the
 * view's series bindings into ECharts series options. The MVP types (`line | area | bar |
 * candlestick`, doc 02) are registered here as built-ins.
 */
import type {
  BarSeriesOption,
  CandlestickSeriesOption,
  EChartsOption,
  LineSeriesOption,
} from 'echarts';

import type { ChartSeries, ChartViewConfig } from './chart-config.js';

/** The streaming series options the MVP builders emit. */
type StreamSeriesOption = LineSeriesOption | BarSeriesOption | CandlestickSeriesOption;

/** A chart-type → series builder (charts.md `ChartOptionBuilder`). Pure: bindings in, skeletons out. */
export type ChartOptionBuilder = (series: readonly ChartSeries[]) => StreamSeriesOption[];

const builders = new Map<string, ChartOptionBuilder>();

/** Register a series builder for a chart type (the Phase-2 `registerChartType` extension point). */
export function registerChartType(name: string, builder: ChartOptionBuilder): void {
  builders.set(name, builder);
}

/** Series with a y `column` binding (line/area/bar); the candlestick path uses `ohlc` instead. */
function xySeries(series: readonly ChartSeries[]): ChartSeries[] {
  return series.filter((s) => s.column !== undefined);
}

/** Line/area builder: `area` adds a fill. Per-series `color` overrides the theme palette entry. */
function lineBuilder(area: boolean): ChartOptionBuilder {
  return (series) =>
    xySeries(series).map<LineSeriesOption>((s) => ({
      id: s.id,
      name: s.name ?? s.id,
      type: 'line',
      showSymbol: false,
      // Streaming series animate off (charts.md L3/R2: ≤1 setOption/frame, no per-point tweening).
      animation: false,
      ...(area ? { areaStyle: {} } : {}),
      ...(s.color !== undefined
        ? { itemStyle: { color: s.color }, lineStyle: { color: s.color } }
        : {}),
      data: [],
    }));
}

const barBuilder: ChartOptionBuilder = (series) =>
  xySeries(series).map<BarSeriesOption>((s) => ({
    id: s.id,
    name: s.name ?? s.id,
    type: 'bar',
    animation: false,
    ...(s.color !== undefined ? { itemStyle: { color: s.color } } : {}),
    data: [],
  }));

// Candlestick up/down colours come from the theme (`--sc-up`/`--sc-down`, echarts-theme.ts); a
// per-series single `color` would mis-paint both directions, so it is intentionally not applied here.
const candlestickBuilder: ChartOptionBuilder = (series) =>
  series
    .filter((s) => s.ohlc !== undefined)
    .map<CandlestickSeriesOption>((s) => ({
      id: s.id,
      name: s.name ?? s.id,
      type: 'candlestick',
      animation: false,
      data: [],
    }));

registerChartType('line', lineBuilder(false));
registerChartType('area', lineBuilder(true));
registerChartType('bar', barBuilder);
registerChartType('candlestick', candlestickBuilder);

/**
 * Build the base ECharts option for a chart view: grid + axes from `xAxis`/value y, an axis-trigger
 * tooltip with a crosshair, inside+slider dataZoom, a scrollable legend, and the per-type series
 * skeletons. `data` is left empty — the rAF flush supplies it by series id (chart-stream.ts).
 */
export function buildChartOption(config: ChartViewConfig): EChartsOption {
  const builder = builders.get(config.chartType);
  if (builder === undefined) {
    throw new Error(`SolisChart: no builder registered for chart type "${config.chartType}"`);
  }
  const series = builder(config.series);
  return {
    animation: false,
    grid: { left: 8, right: 8, top: 28, bottom: 28, containLabel: true },
    legend: { type: 'scroll', data: series.map((s) => String(s.name ?? s.id)) },
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    dataZoom: [{ type: 'inside' }, { type: 'slider' }],
    // A time axis auto-scales to its data extent; a category axis derives its categories from the x
    // values (`scale` is a value/log-axis option only, so it lives on the y axis).
    xAxis: { type: config.xAxis.type === 'time' ? 'time' : 'category' },
    yAxis: { type: 'value', scale: true },
    series,
  };
}
