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
 * `registerChartType` is the Phase-2 extension point; the cartesian types (`line | area | bar`, doc 02)
 * are registered as built-ins. Candlestick is the finance pack's (`finance.candlestick`, ADR-0045 D9).
 */
import type {
  BarSeriesOption,
  DefaultLabelFormatterCallbackParams,
  EChartsOption,
  LineSeriesOption,
  ScatterSeriesOption,
  TooltipComponentFormatterCallbackParams,
  YAXisComponentOption,
} from 'echarts';

import type { ChartSeries, ChartViewConfig } from './chart-config.js';
import { stackKeyOf } from './stack-align.js';

/** The streaming series options the cartesian builders emit. */
export type ChartSeriesOption = LineSeriesOption | BarSeriesOption | ScatterSeriesOption;

/**
 * The axis and stack members a template contributes to any cartesian series (T26/T27): a right-axis
 * series sits on axis 1, and a stacked one names its stack by group AND axis ({@link stackKeyOf}), so a
 * group that reached the client spanning both axes never sums across them.
 */
function axisAndStack(template: ChartSeries): { yAxisIndex?: number; stack?: string } {
  const stack = stackKeyOf(template);
  return {
    ...(template.yAxis === 'right' ? { yAxisIndex: 1 } : {}),
    ...(stack !== undefined ? { stack } : {}),
  };
}

/** The resolved presentation for one series instance: its id/name and an optional explicit colour. */
export interface SeriesInstanceRef {
  id: string;
  name: string;
  /** Explicit colour; when absent the ECharts theme palette cycles (distinct colours per series). */
  color?: string;
}

/**
 * A chart-type → per-series builder (charts.md `ChartOptionBuilder`, now per-series). The `template`
 * carries the binding (`column`); the `instance` carries the resolved id/name/colour. Returns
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

/** The characters ECharts' own `encodeHTML` encodes, and their entities. */
const HTML_ENTITIES: Record<string, string> = {
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
};

/**
 * Tooltip text as HTML: `TooltipView` inserts a function formatter's return value as raw HTML, so a
 * formatter over data encodes it here (the same five characters as ECharts' `encodeHTML`; the content
 * is element content, never an attribute). A string template would encode for us, but `formatTpl`
 * substitutes each placeholder with `String.replace` in turn, so a `$&` or a `{c0}` in a name reads
 * as template syntax, and the template has no escape (#344, #349).
 */
export function tooltipText(text: string): string {
  return text.replace(/[&<>"']/g, (c) => HTML_ENTITIES[c] ?? c);
}

/** The one datum of an item tooltip; an array (an axis trigger, never set here) shows its first. */
function itemOf(
  params: TooltipComponentFormatterCallbackParams
): DefaultLabelFormatterCallbackParams | undefined {
  return Array.isArray(params) ? params[0] : params;
}

/**
 * The pie's and histogram's item tooltip: "<name>: <raw value>", HTML-encoded. Their values are
 * numbers; any other value (an array or object datum, never fed to these charts) shows as blank.
 */
export function nameValueTooltip(params: TooltipComponentFormatterCallbackParams): string {
  const item = itemOf(params);
  if (item === undefined) {
    return '';
  }
  const value = typeof item.value === 'number' || typeof item.value === 'string' ? item.value : '';
  return tooltipText(`${item.name}: ${String(value)}`);
}

/** The heatmap's item tooltip: the cell's name, which carries the whole line, HTML-encoded. */
export function nameTooltip(params: TooltipComponentFormatterCallbackParams): string {
  const item = itemOf(params);
  return item === undefined ? '' : tooltipText(item.name);
}

/**
 * The pie's slice label: the name as is. A label is canvas text, not HTML, and it sets no `rich`
 * styles, so zrender parses no `{style|…}` token in it; a `{b}` template would read `{c0}` or `{@…}`.
 */
function nameLabel(params: DefaultLabelFormatterCallbackParams): string {
  return params.name;
}

/**
 * The pie option (features/charts/pie.md T18): rows-as-slices with the feed supplying keyed
 * `{name, value, itemStyle}` data. `stillShowZeroSum: false` — the ECharts default draws N
 * EQUAL slices from all-zero data (a confident chart of nothing); with it off, the feed's
 * empty/degenerate emission shows the muted empty circle as the explicit no-data state. The
 * tooltip is "name: value" ({@link nameValueTooltip}) — name + RAW value; `{d}` percentages are
 * FORBIDDEN (computed over the shown top-N, they'd read as a share of the whole — the
 * no-other-bucket decision's counterpart).
 */
function buildPieOption(): EChartsOption {
  return {
    animation: false,
    tooltip: { trigger: 'item', formatter: nameValueTooltip },
    series: [
      {
        id: PIE_SERIES_ID,
        type: 'pie',
        stillShowZeroSum: false,
        label: { show: true, formatter: nameLabel },
        data: [],
      },
    ],
  };
}

registerChartOptionBuilder('pie', buildPieOption);

/** The histogram's single series id — the flush's merge-by-id must land on the builder's series. */
export const HISTOGRAM_SERIES_ID = 'histogram-bins';

/** The id of the histogram's centred no-data text, toggled through the feed's option patch (T29). */
export const HISTOGRAM_NO_DATA_ID = 'sc-histogram-no-data';

/**
 * The histogram option (features/charts/histogram.md T29): a category axis of bin labels (supplied by
 * the feed's option patch on every paint, since they move with the data extent), a count axis, one bar
 * series whose bins touch (`barCategoryGap: '0%'`, so it reads as a distribution rather than a set of
 * categories), and the explicit no-data state — a centred `graphic` text, shown until there are counts.
 * A bar option has no `stillShowZeroSum`, the pie's mechanism.
 */
function buildHistogramOption(): EChartsOption {
  return {
    animation: false,
    grid: { left: 8, right: 8, top: 12, bottom: 8, containLabel: true },
    tooltip: { trigger: 'item', formatter: nameValueTooltip },
    xAxis: { type: 'category', data: [] },
    yAxis: { type: 'value', minInterval: 1 },
    series: [
      { id: HISTOGRAM_SERIES_ID, type: 'bar', barCategoryGap: '0%', animation: false, data: [] },
    ],
    graphic: [
      {
        id: HISTOGRAM_NO_DATA_ID,
        type: 'text',
        left: 'center',
        top: 'middle',
        invisible: false,
        style: { text: 'awaiting data', fontSize: 13, opacity: 0.6 },
      },
    ],
  };
}

registerChartOptionBuilder('histogram', buildHistogramOption);

/** The heatmap's single series id — the flush's merge-by-id must land on the builder's series. */
export const HEATMAP_SERIES_ID = 'heatmap-cells';

/** The id of the heatmap's centred no-data text, toggled through the feed's option patch (T31). */
export const HEATMAP_NO_DATA_ID = 'sc-heatmap-no-data';

/**
 * The heatmap option (features/charts/heatmap.md T31): two category axes whose labels the feed supplies
 * on every paint (they move with the rows), y read top-down (`inverse`), one `heatmap` series of
 * `[xi, yi, colour, raw]` cells, a continuous `visualMap` key on the right edge keyed on the colour
 * dimension (its range and theme colour also come from the feed; one hue whose alpha rises with the
 * value, so a measured low cell stays visibly distinct from an absent one), and the histogram's
 * no-data text.
 */
function buildHeatmapOption(): EChartsOption {
  return {
    animation: false,
    grid: { left: 8, right: 72, top: 12, bottom: 8, containLabel: true },
    // A cell's name carries category labels from data: `nameTooltip` HTML-encodes it.
    tooltip: { trigger: 'item', formatter: nameTooltip },
    xAxis: { type: 'category', data: [], splitArea: { show: false } },
    yAxis: { type: 'category', data: [], inverse: true, splitArea: { show: false } },
    visualMap: {
      type: 'continuous',
      dimension: 2,
      min: 0,
      max: 1,
      calculable: false,
      orient: 'vertical',
      right: 8,
      top: 'middle',
      itemHeight: 120,
    },
    series: [
      {
        id: HEATMAP_SERIES_ID,
        type: 'heatmap',
        animation: false,
        progressive: 0,
        emphasis: { itemStyle: { borderWidth: 1 } },
        data: [],
      },
    ],
    graphic: [
      {
        id: HEATMAP_NO_DATA_ID,
        type: 'text',
        left: 'center',
        top: 'middle',
        invisible: false,
        style: { text: 'awaiting data', fontSize: 13, opacity: 0.6 },
      },
    ],
  };
}

registerChartOptionBuilder('heatmap', buildHeatmapOption);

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
      ...axisAndStack(template),
      // A stacked member is drawn from HELD (as-of) values, so it draws as a step that holds each value
      // until the next point (T26; measured: `end` holds, `start` rises first). A linear segment would
      // show a slope between two grid points that no member had.
      ...(template.stack !== undefined ? { step: 'end' as const } : {}),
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
    ...axisAndStack(template),
    ...(instance.color !== undefined ? { itemStyle: { color: instance.color } } : {}),
    data: [],
  };
};

/**
 * Scatter (T28): one ECharts `scatter` series per declared series; the feed supplies `{value, name}`
 * items, one per row. Never stacked (publish refuses it, and the interpreter drops it).
 */
const scatterSeriesBuilder: ChartSeriesBuilder = (template, instance) => {
  if (template.column === undefined) {
    return null;
  }
  return {
    id: instance.id,
    name: instance.name,
    type: 'scatter',
    animation: false,
    symbolSize: 6,
    ...(template.yAxis === 'right' ? { yAxisIndex: 1 } : {}),
    ...(instance.color !== undefined ? { itemStyle: { color: instance.color } } : {}),
    data: [],
  };
};

registerChartType('line', lineSeriesBuilder(false));
registerChartType('scatter', scatterSeriesBuilder);
registerChartType('area', lineSeriesBuilder(true));
registerChartType('bar', barSeriesBuilder);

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
 * The grid's extra top inset when an axis is named (T27). Measured (echarts 6.1.0 SSR, 12 px names): a
 * name's centre sits 21 px above the grid top, so its text reaches 27 px above. 22 px clears both
 * legend placements: bottom legend → grid top 34, name 7..19 px; top legend (0..26 px) → grid top 56,
 * name 29..41 px. 18 px would overlap the top legend by a pixel.
 */
export const AXIS_NAME_BAND = 22;

/**
 * The value axes (T27): `[left]`, or `[left, right]` when any series is on the right. The right axis
 * draws no split lines of its own (two sets of grid lines over one plot read as one misaligned set). An
 * axis carrying a stack includes zero (`scale: false`, T26): an area fills down to the axis minimum, so
 * a scaled minimum above zero would cut off the bottom band.
 */
function yAxesOf(config: ChartViewConfig): YAXisComponentOption[] {
  const onRight = config.series.some((s) => s.yAxis === 'right');
  const stacked = (side: 'left' | 'right'): boolean =>
    config.series.some((s) => s.stack !== undefined && (s.yAxis ?? 'left') === side);
  const axis = (side: 'left' | 'right'): YAXisComponentOption => {
    const name = config.yAxes?.[side]?.name;
    return {
      type: 'value',
      scale: !stacked(side),
      ...(name !== undefined ? { name } : {}),
      ...(side === 'right' ? { position: 'right', splitLine: { show: false } } : {}),
    };
  };
  return onRight ? [axis('left'), axis('right')] : [axis('left')];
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
  const series = primary;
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
  const yAxis = yAxesOf(config);
  const named = yAxis.some((axis) => axis.name !== undefined);
  // An axis name sits above its axis, so it needs its own band in the grid's top inset (T27).
  const gridTop = (legendAtTop ? 34 : 12) + (named ? AXIS_NAME_BAND : 0);
  const sliderBottom = legendAtTop ? 8 : 34;

  return {
    animation: false,
    // Legend, axis labels, and slider each own their strip (#112) wherever the legend band goes
    // (#117): top → grid {top:34, bottom:30}, slider 8..24; bottom → grid {top:12, bottom:56},
    // slider 34..50, legend 0..26.
    grid: { left: 8, right: 8, top: gridTop, bottom: legendAtTop ? 30 : 56, containLabel: true },
    legend,
    // A scatter's tooltip is per POINT (T28): an axis tooltip on a value x snaps to the nearest x and
    // lists every series there, an arbitrary set of unrelated dots.
    tooltip:
      config.chartType === 'scatter'
        ? { trigger: 'item' }
        : { trigger: 'axis', axisPointer: { type: 'cross' } },
    dataZoom: [{ type: 'inside' }, { type: 'slider', bottom: sliderBottom, height: 16 }],
    xAxis: { type: xType },
    yAxis,
    series,
  };
}
