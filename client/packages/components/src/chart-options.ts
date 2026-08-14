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
 * fan-out (registered at runtime; T10b) share it, so series shaping never forks.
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

/**
 * Whole-option builders for NON-cartesian types (#123): the per-series registry above shapes series
 * INSIDE the cartesian scaffold (grid/axes/legend/zoom) and stays closed + cartesian; a type
 * registered here returns a complete, self-contained option and `buildChartOption` hands it back
 * verbatim — no cartesian members at all.
 */
export type ChartOptionBuilder = (config: ChartViewConfig) => EChartsOption;

const optionBuilders = new Map<string, ChartOptionBuilder>();

export function registerChartOptionBuilder(name: string, builder: ChartOptionBuilder): void {
  optionBuilders.set(name, builder);
}

/** The gauge's single series id — the flush (merge-by-id) must land on the builder's series. */
export const GAUGE_SERIES_ID = 'gauge-value';

/** The pie's single series id — same merge-by-id coupling as the gauge. */
export const PIE_SERIES_ID = 'pie-slices';

/**
 * The pie option (features/charts/pie.md T18): rows-as-slices with the feed supplying keyed
 * `{name, value, itemStyle}` data. `stillShowZeroSum: false` — the ECharts default draws N
 * EQUAL slices from all-zero data (a confident chart of nothing); with it off, the feed's
 * empty/degenerate emission shows the muted empty circle as the explicit no-data state. The
 * tooltip is `{b}: {c}` — name + RAW value; `{d}` percentages are FORBIDDEN (computed over the
 * shown top-N, they'd read as a share of the whole — the no-other-bucket decision's
 * counterpart).
 */
function buildPieOption(): EChartsOption {
  return {
    animation: false,
    tooltip: { trigger: 'item', formatter: '{b}: {c}' },
    series: [
      {
        id: PIE_SERIES_ID,
        type: 'pie',
        stillShowZeroSum: false,
        label: { show: true, formatter: '{b}' },
        data: [],
      },
    ],
  };
}

registerChartOptionBuilder('pie', buildPieOption);

/**
 * The dial's shared radius and its UNLABELLED centre (#132, gauge.md T20). The dial fills its
 * region either way — ECharts' default 75% left 53px above the arc and 93px below at the demo's
 * dial size, plus a dead 90° wedge beneath it.
 */
const GAUGE_RADIUS = '88%';
export const GAUGE_UNLABELLED_CENTER: [string, string] = ['50%', '50%'];

/**
 * The gauge option (features/charts/gauge.md T16): one dial, min/max/unit from the binding; the detail
 * formatter renders the awaiting-value state (a non-finite datum) as an em-dash — never a fake 0.
 * The feed swaps the single datum in place (current-value semantics).
 *
 * Emits the UNLABELLED base only (#132): whether the region currently has a name is RUNTIME state
 * that can flip mid-life (a title added or removed by a live METADATA_UPDATE, a claim released when
 * the dial falls back to an error), and this builder sees only `config`. The runtime patches the
 * labelled geometry through {@link gaugeLabelPatch}, so one place owns everything the name affects.
 */
function buildGaugeOption(config: ChartViewConfig): EChartsOption {
  const binding = config.gauge;
  const unit = binding?.unit ?? '';
  return {
    animation: false,
    series: [
      {
        id: GAUGE_SERIES_ID,
        type: 'gauge',
        radius: GAUGE_RADIUS,
        center: GAUGE_UNLABELLED_CENTER,
        min: binding?.min ?? 0,
        max: binding?.max ?? 100,
        // Values outside [min,max] pin the needle at the bound while the label shows the actual
        // reading (T16) — ECharts clamps the needle natively; the formatter never clamps.
        detail: {
          formatter: (value: number): string =>
            Number.isFinite(value) ? `${String(Math.round(value * 10) / 10)}${unit}` : '—',
        },
        // Awaiting-value until the feed delivers: no needle, em-dash detail.
        data: [Number.NaN],
      },
    ],
  };
}

registerChartOptionBuilder('gauge', buildGaugeOption);

/**
 * The label-dependent half of the dial's geometry (#132, gauge.md T20), applied at runtime because
 * only the runtime knows whether the region currently HAS a name. The centre moves AWAY from the
 * labelled side so the label gets margin without shrinking the dial: measured (echarts 6.1, three
 * region shapes) neither the arc nor the label clips at these values, and a top label at the
 * unmoved centre clipped off the canvas.
 */
export function gaugeLabelPatch(position: 'top' | 'bottom' | undefined): {
  center: [string, string];
  title: { offsetCenter: [number, string] };
} {
  return position === 'top'
    ? { center: ['50%', '56%'], title: { offsetCenter: [0, '-108%'] } }
    : { center: ['50%', '46%'], title: { offsetCenter: [0, '80%'] } };
}

/**
 * The label's truncation width in px — derived from the DIAL's geometry, not from region width
 * alone (gauge.md T20). A bottom label sits just past the arc's endpoint tips and horizontally
 * BETWEEN them, so its free span is only ~1.4r; a flat fraction of the region would exceed that at
 * every measured shape (527px vs ~118px at 620×190) and let a long name overprint the arc ends. A
 * top label clears the arc entirely, so the full region fraction really is free.
 */
export function gaugeLabelWidth(
  position: 'top' | 'bottom' | undefined,
  widthPx: number,
  heightPx: number
): number {
  const regionBound = 0.85 * widthPx;
  if (position === 'top' || heightPx <= 0) {
    // An UNKNOWN box (a panel mounted hidden reports 0×0) must fall back to the region bound: a
    // radius of 0 would otherwise collapse the width to 1px and render the name as a bare
    // ellipsis — an anonymous dial, with its caption already clipped away.
    return Math.max(1, Math.round(regionBound));
  }
  // radius resolves against min(w,h)/2 — the same basis ECharts uses for a percentage radius.
  const radius = (Number.parseFloat(GAUGE_RADIUS) / 100) * (Math.min(widthPx, heightPx) / 2);
  return Math.max(1, Math.round(Math.min(regionBound, 1.4 * radius)));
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

/** Bullish/bearish colours for per-bar volume tinting, resolved from the active theme (issue #55). */
export interface VolumeTint {
  up: string;
  down: string;
}

/**
 * The single candle template that gets a paired volume bar, or `undefined` for none. Only **one** volume
 * pane is supported (issue #55): multiple candle templates — or a multi-key `seriesKey` fan-out — would
 * overlap their volume bars on the one shared volume grid, and the candles themselves already overlap, so
 * an elaborate multi-volume layout is false correctness (deferred behind a real OHLC source). So volume
 * renders only for the FIRST `volume`+`ohlc` template, and for a `seriesKey` chart only when the fan-out
 * is single-key (`seriesCap === 1`). This is the ONE decision point shared by the option builder, the
 * data feeds, and the runtime series registration, so all three agree on exactly which volume exists.
 */
export function volumeTemplate(config: ChartViewConfig): ChartSeries | undefined {
  if (config.chartType !== 'candlestick') {
    return undefined;
  }
  const seriesKeyed = config.seriesKey !== undefined && config.seriesKey !== '';
  if (seriesKeyed && config.seriesCap !== 1) {
    return undefined; // a multi-key fan-out's volume bars would overlap — suppressed (issue #55)
  }
  return config.series.find((t) => t.volume !== undefined && t.ohlc !== undefined);
}

/**
 * The ECharts series id of a candlestick template's paired volume bar. Shared by the option builder and
 * the data feed so the flush (merge-by-id) lands the volume data on the right series. The `seriesKey`
 * fan-out uses raw data VALUES as candle series ids (issue #55), so the volume id is namespaced with a
 * leading NUL delimiter — a control char that isn't expected in our decoded-string data path. A candle id
 * (a value) equals a volume id only if a value STARTS WITH that NUL marker, so in practice they never
 * collide. (A plain suffix like `id + '::vol'` would collide with a value literally `<other>::vol`.)
 */
export function volumeSeriesId(baseId: string): string {
  return `\u0000vol:${baseId}`;
}

/**
 * The paired volume bar for a candlestick template (T17 "volume sub-chart", features/charts/candlestick.md), bound to the volume grid
 * (xAxisIndex/yAxisIndex 1). Returns `null` when the template declares no `volume`. Axis indices live
 * here (not in the per-type builder) so the candlestick series stays grid-agnostic for the single-grid
 * and seriesKey paths.
 */
export function buildVolumeSeries(
  template: ChartSeries,
  instance: SeriesInstanceRef,
  tint?: VolumeTint
): ChartSeriesOption | null {
  // Volume needs the candle too — the bar carries its candle's direction, and the data feed requires
  // open/close (chart-stream.ts). No ohlc ⇒ no candle series either, so no paired volume bar (issue #55).
  if (template.volume === undefined || template.ohlc === undefined) {
    return null;
  }
  return {
    id: volumeSeriesId(instance.id),
    name: `${instance.name} Vol`,
    type: 'bar',
    xAxisIndex: 1,
    yAxisIndex: 1,
    animation: false,
    // Per-bar up/down tint driven by the volume feed's direction dimension `[x, vol, dir]` (dir `0` =
    // down), so a volume bar matches its candle (issue #55). Omitted (theme default) with no tint.
    ...(tint !== undefined
      ? {
          itemStyle: {
            color: (params: { value?: unknown }): string => {
              const value = params.value;
              const dir = Array.isArray(value) ? (value as unknown[])[2] : undefined;
              return dir === 0 ? tint.down : tint.up;
            },
          },
        }
      : {}),
    data: [],
  };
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

/** The paired volume bar for a candlestick config — at most one (the primary; {@link volumeTemplate}). */
function staticVolumeSeries(config: ChartViewConfig, tint?: VolumeTint): ChartSeriesOption[] {
  const template = volumeTemplate(config);
  if (template === undefined) {
    return [];
  }
  const series = buildVolumeSeries(
    template,
    { id: template.id, name: template.name ?? template.id },
    tint
  );
  return series !== null ? [series] : [];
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
export function buildChartOption(config: ChartViewConfig, volumeTint?: VolumeTint): EChartsOption {
  const dynamic = isSeriesKeyed(config);
  // A time/value axis auto-scales to its data extent; a category axis derives its categories from
  // the x values (`scale` is a value/log-axis option only, so it lives on the y axis). The three
  // kinds map 1:1 onto ECharts' own (T21) — the interpreter has already resolved the declared kind
  // fail-closed, so there is no default-to-time guess left to make here.
  const xType = config.xAxis.type;
  const wholeOption = optionBuilders.get(config.chartType);
  if (wholeOption !== undefined) {
    return wholeOption(config); // a non-cartesian type: self-contained, no cartesian scaffold
  }
  const primary = dynamic ? [] : staticSeries(config);
  // Volume sub-chart (at most one pane, {@link volumeTemplate}): the static path builds the one bar now;
  // a single-key seriesKey candlestick registers its bar at runtime (issue #55), but the volume PANE
  // (grids/axes) is still set up here so that fanned volume bar has a grid 1 to bind to.
  const volume = dynamic ? [] : staticVolumeSeries(config, volumeTint);
  const wantsVolumePane = volumeTemplate(config) !== undefined;
  const series = [...primary, ...volume];
  // Explicit layout (#112): without a position the legend lands wherever ECharts defaults it,
  // colliding with the x-axis labels + zoom slider in the bottom strip. It gets its OWN band —
  // top, or (the default, #117) bottom — and the other strips re-derive their insets below.
  // `right` would be silently DISCARDED by ECharts alongside `left` (box layout permits one);
  // the true right inset rides the padding instead (review of !304, measured on 6.1.0).
  const legendAtTop = config.legendPosition === 'top';
  // ECharts box layout: give the legend exactly ONE vertical anchor (top xor bottom).
  const legendAnchor = legendAtTop ? { top: 0 } : { bottom: 0 };
  const legend: EChartsOption['legend'] = dynamic
    ? { type: 'scroll', ...legendAnchor, left: 8, padding: [5, 8, 5, 5] }
    : {
        type: 'scroll',
        ...legendAnchor,
        left: 8,
        padding: [5, 8, 5, 5],
        data: series.map((s) => String(s.name ?? s.id)),
      };
  // The band stack per position (#112 measurements carried over; LEGEND_BAND = 26px):
  // top:    legend 0..26 → grid top 34; labels + slider keep the #112 bottom strip (slider 8..24).
  // bottom: grid top 12; slider shifts up by the band (bottom 34); the legend owns 0..26.
  const gridTop = legendAtTop ? 34 : 12;
  const sliderBottom = legendAtTop ? 8 : 34;

  if (wantsVolumePane) {
    // Dual grid: candlestick on grid 0 (default axis indices), the volume bars on grid 1. A shared
    // dataZoom and a linked axisPointer keep the two panes in lockstep (charts/candlestick.md T17 sub-chart).
    return {
      animation: false,
      legend,
      tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
      axisPointer: { link: [{ xAxisIndex: 'all' }] },
      grid: [
        // Top clearance holds the legend band only when the legend is up there (#112/#117); the
        // degenerate-overlap threshold is per-branch below (both accepted — the chart is
        // unreadable at those heights either way).
        { left: 50, right: 16, top: gridTop, height: '54%' },
        // BOTTOM-anchored (not a % height): the volume pane shrinks on short panels so its
        // x-axis labels keep a constant clearance above the slider band (measured in the !304
        // review — a % height overprinted the slider below ~360px). Trade: the pane grows a
        // little past 16% on tall panels.
        // top branch: the #112 baseline exactly (height 0.28H−52; degenerates below ~186px).
        // bottom branch: the legend's 26px band sits underneath, so the pane's TOP anchor rises
        // to 66% to track the #112 height curve (0.34H−78 ≈ 0.28H−52 around typical panel
        // heights; degenerates below ~229px — #117 design review, accepted).
        legendAtTop
          ? { left: 50, right: 16, top: '72%', bottom: 52 }
          : { left: 50, right: 16, top: '66%', bottom: 78 },
      ],
      dataZoom: [
        { type: 'inside', xAxisIndex: [0, 1] },
        // The slider's drag handles overhang the declared band by ~7px (bottom 6 clipped them by
        // 1px at the #112 baseline); height 16 keeps the same 24px total band, shifted up by the
        // legend band when the legend sits at the bottom.
        { type: 'slider', xAxisIndex: [0, 1], bottom: sliderBottom, height: 16 },
      ],
      xAxis: [
        { type: xType, gridIndex: 0, axisLabel: { show: false }, axisTick: { show: false } },
        { type: xType, gridIndex: 1 },
      ],
      yAxis: [
        { type: 'value', scale: true, gridIndex: 0 },
        { type: 'value', gridIndex: 1, splitNumber: 2 },
      ],
      series,
    };
  }

  return {
    animation: false,
    // Legend, axis labels, and slider each own their strip (#112) wherever the legend band goes
    // (#117): top → grid {top:34, bottom:30}, slider 8..24; bottom → grid {top:12, bottom:56},
    // slider 34..50, legend 0..26.
    grid: { left: 8, right: 8, top: gridTop, bottom: legendAtTop ? 30 : 56, containLabel: true },
    legend,
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    dataZoom: [{ type: 'inside' }, { type: 'slider', bottom: sliderBottom, height: 16 }],
    xAxis: { type: xType },
    yAxis: { type: 'value', scale: true },
    series,
  };
}
