/**
 * Pure ECharts option builders for {@link SolisChart} (components/frontend/charts.md §Internal
 * design). A {@link ChartViewConfig} maps to a base ECharts option — grid, axes, tooltip/crosshair,
 * dataZoom, legend, and per-`chartType` series **skeletons** (empty `data`); the streaming flush
 * fills each series' `data` by id (chart-stream.ts). Kept free of the ECharts runtime (type-only
 * imports) so the option shape is snapshot-testable without a canvas; the React wrapper owns
 * `echarts.init`/`use`.
 *
 * The builder primitive is **per-series** ({@link buildSeries}): one declared template + one resolved
 * instance (id/name/colour) → one ECharts series. Both the static path here and the `seriesKey`
 * fan-out (chart-stream.ts, registered at runtime) share it, so series shaping never forks.
 * `registerChartType` is the Phase-2 extension point; the MVP types (`line | area | bar |
 * candlestick`, doc 02) are registered as built-ins.
 */
import type {
  BarSeriesOption,
  CandlestickSeriesOption,
  EChartsOption,
  LineSeriesOption,
} from 'echarts';

import type { ChartSeries, ChartViewConfig } from './chart-config.js';

/** The streaming series options the MVP builders emit. */
export type ChartSeriesOption = LineSeriesOption | BarSeriesOption | CandlestickSeriesOption;

/** The resolved presentation for one series instance: its id/name and an optional explicit colour. */
export interface SeriesInstanceRef {
  id: string;
  name: string;
  /** Explicit colour; when absent the ECharts theme palette cycles (distinct colours per series). */
  color?: string;
}

/**
 * A chart-type → per-series builder (charts.md `ChartOptionBuilder`, now per-series). The `template`
 * carries the binding (`column` / `ohlc`); the `instance` carries the resolved id/name/colour. Returns
 * `null` when the template lacks the binding the type needs (e.g. a line series with no `column`).
 */
export type ChartSeriesBuilder = (
  template: ChartSeries,
  instance: SeriesInstanceRef
) => ChartSeriesOption | null;

const builders = new Map<string, ChartSeriesBuilder>();

/** Register a per-series builder for a chart type (the Phase-2 `registerChartType` extension point). */
export function registerChartType(name: string, builder: ChartSeriesBuilder): void {
  builders.set(name, builder);
}

/** Line/area builder: `area` adds a fill. An explicit instance colour overrides the theme palette. */
function lineSeriesBuilder(area: boolean): ChartSeriesBuilder {
  return (template, instance) => {
    if (template.column === undefined) {
      return null;
    }
    return {
      id: instance.id,
      name: instance.name,
      type: 'line',
      showSymbol: false,
      // Streaming series animate off (charts.md L3/R2: ≤1 setOption/frame, no per-point tweening).
      animation: false,
      ...(area ? { areaStyle: {} } : {}),
      ...(instance.color !== undefined
        ? { itemStyle: { color: instance.color }, lineStyle: { color: instance.color } }
        : {}),
      data: [],
    };
  };
}

const barSeriesBuilder: ChartSeriesBuilder = (template, instance) => {
  if (template.column === undefined) {
    return null;
  }
  return {
    id: instance.id,
    name: instance.name,
    type: 'bar',
    animation: false,
    ...(instance.color !== undefined ? { itemStyle: { color: instance.color } } : {}),
    data: [],
  };
};

// Candlestick up/down colours come from the theme (`--sc-up`/`--sc-down`, echarts-theme.ts); a
// per-series single colour would mis-paint both directions, so it is intentionally not applied here.
const candlestickSeriesBuilder: ChartSeriesBuilder = (template, instance) => {
  if (template.ohlc === undefined) {
    return null;
  }
  return {
    id: instance.id,
    name: instance.name,
    type: 'candlestick',
    animation: false,
    data: [],
  };
};

registerChartType('line', lineSeriesBuilder(false));
registerChartType('area', lineSeriesBuilder(true));
registerChartType('bar', barSeriesBuilder);
registerChartType('candlestick', candlestickSeriesBuilder);

/**
 * Build one ECharts series from a template + instance, or `null` when the template lacks the binding
 * the chart type needs. Throws for an unregistered chart type. Shared by the static path and the
 * `seriesKey` fan-out.
 */
export function buildSeries(
  chartType: string,
  template: ChartSeries,
  instance: SeriesInstanceRef
): ChartSeriesOption | null {
  const builder = builders.get(chartType);
  if (builder === undefined) {
    throw new Error(`SolisChart: no builder registered for chart type "${chartType}"`);
  }
  return builder(template, instance);
}

/** The static series skeletons for a config: one per declared series (the non-`seriesKey` path). */
function staticSeries(config: ChartViewConfig): ChartSeriesOption[] {
  const out: ChartSeriesOption[] = [];
  for (const template of config.series) {
    const series = buildSeries(config.chartType, template, {
      id: template.id,
      name: template.name ?? template.id,
      color: template.color,
    });
    if (series !== null) {
      out.push(series);
    }
  }
  return out;
}

/** True when the view fans series out dynamically by a `seriesKey` column. */
function isSeriesKeyed(config: ChartViewConfig): boolean {
  return config.seriesKey !== undefined && config.seriesKey !== '';
}

/**
 * Build the base ECharts option for a chart view: grid + axes, an axis-trigger tooltip with a
 * crosshair, inside+slider dataZoom, a legend, and the per-type series skeletons. `data` is empty —
 * the rAF flush supplies it by series id (chart-stream.ts). A `seriesKey` view carries no series and
 * no fixed legend `data`: series are registered at runtime (one per distinct key value) and the legend
 * auto-derives from them.
 */
export function buildChartOption(config: ChartViewConfig): EChartsOption {
  const dynamic = isSeriesKeyed(config);
  const series = dynamic ? [] : staticSeries(config);
  return {
    animation: false,
    grid: { left: 8, right: 8, top: 28, bottom: 28, containLabel: true },
    legend: dynamic
      ? { type: 'scroll' }
      : { type: 'scroll', data: series.map((s) => String(s.name ?? s.id)) },
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    dataZoom: [{ type: 'inside' }, { type: 'slider' }],
    // A time axis auto-scales to its data extent; a category axis derives its categories from the x
    // values (`scale` is a value/log-axis option only, so it lives on the y axis).
    xAxis: { type: config.xAxis.type === 'time' ? 'time' : 'category' },
    yAxis: { type: 'value', scale: true },
    series,
  };
}
