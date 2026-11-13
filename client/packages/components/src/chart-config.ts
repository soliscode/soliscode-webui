/**
 * The normalized chart-view configuration the chart (SolisChart) consumes, built from view
 * metadata (doc 07 view `config` block; features/charts.md, components/frontend/charts.md). Like
 * {@link ./table-config}, it lives in `@soliscode/components` — below the shell's interpreter — so
 * the chart depends on no shell types; the shell parses metadata into this shape.
 *
 * Core chart types are `line | area | bar | gauge | pie | scatter | histogram | heatmap` (doc 02;
 * features/charts/line-bar-area.md T1, scatter.md T28, histogram.md T29, heatmap.md T31).
 * Candlestick moved to the finance panel pack (`finance.candlestick`, ADR-0045 D9). The full
 * ECharts catalog arrives in Phase 2 via an `echartsOptions` pass-through (T2), not modeled here.
 * This is the structural contract; presentation defaults (palette colors, axis fonts, point
 * budgets) are applied by the chart from the active theme, not baked in here.
 */

/** The core chart types (features/charts.md T2). */
export type ChartType =
  | 'line'
  | 'area'
  | 'bar'
  | 'gauge'
  | 'pie'
  | 'scatter'
  | 'histogram'
  | 'heatmap';

/** A value axis a series draws on (features/charts/line-bar-area.md T27, metadata 1.30). */
export type ChartYAxisSide = 'left' | 'right';

/**
 * The scatter rows-as-points options (features/charts/scatter.md T28, metadata 1.30): `label` names the
 * column whose value labels a point in the tooltip, `limit` is the row window (1..1000, default 1000).
 * Present iff {@link ChartViewConfig.chartType} is `scatter`; below 1.30 it holds the defaults.
 */
export interface ScatterBinding {
  label?: string;
  limit: number;
}

/**
 * The histogram binding (features/charts/histogram.md T29, metadata 1.30): the numeric `column` is
 * counted into `bins` equal-width bins over the fixed `[min, max]` when both are set, else over the
 * data's own extent; `limit` is the row window (1..1000, default 1000).
 */
export interface HistogramBinding {
  column: string;
  bins: number;
  /** Present with {@link max} only: a fixed range with `min < max` and a finite width. */
  min?: number;
  max?: number;
  limit: number;
}

/**
 * The heatmap matrix binding (features/charts/heatmap.md T31, metadata 1.31): each row is a cell at
 * (`x`, `y`) categories coloured by the numeric `value`, over the fixed `[min, max]` scale when both are
 * set, else the data's own extent; `limit` is the x-descending row window (1..1000, default 1000).
 */
export interface HeatmapBinding {
  x: string;
  y: string;
  value: string;
  /** Present with {@link max} only: a fixed scale with `min < max` and a finite width. */
  min?: number;
  max?: number;
  limit: number;
  /**
   * The category column's type where it matters (`timestamp`, `decimal`, `int64`), else absent. Never set by the
   * interpreter: `chart-view` derives both from the SUBSCRIBED schema, which knows a virtual table's
   * column types (heatmap.md §Mechanism).
   */
  xKind?: 'timestamp' | 'decimal' | 'int64';
  yKind?: 'timestamp' | 'decimal' | 'int64';
}

/**
 * The gauge single-value binding (features/charts/gauge.md T16, #123): the value of `column` on the row
 * whose single declared key column (`keyColumn`, interpreter-derived from the table's `key[]`)
 * equals `keyValue` — the key COLUMN's value, not a RecordKey. Current-value semantics.
 */
export interface GaugeBinding {
  keyColumn: string;
  keyValue: string;
  column: string;
  min: number;
  max: number;
  unit?: string;
}

/**
 * The pie rows-as-slices binding (features/charts/pie.md T18, #124): `category` labels each
 * slice (any type, stringified), the numeric `value` column sizes it, and `limit` is the
 * server-sorted top-N subscription window (the `seriesCap` role; 1..50, default 10).
 */
export interface PieBinding {
  category: string;
  value: string;
  limit: number;
}

/**
 * One chart series bound to the view's table. `line | area | bar` series bind a single `column`
 * (the y value). The x value
 * comes from the shared {@link ChartXAxis}. When the view sets `seriesKey`, the declared series act
 * as a template instantiated once per distinct key value (features/charts.md T10).
 */
export interface ChartSeries {
  /** Series id, unique within the view; keys the ECharts series and the data-layer SeriesBuffer. */
  id: string;
  /** Display name (legend/tooltip); falls back to `id` when absent. */
  name?: string;
  /** The y-value column ref (line/area/bar). */
  column?: string;
  /** Value format id (doc 07 formats: price, compactInt, …) for the tooltip/crosshair readout. */
  format?: string;
  /** Optional fixed color; defaults to the next `--sc-ref-series-*` palette entry when absent. */
  color?: string;
  /**
   * The stack group (features/charts/line-bar-area.md T26, metadata 1.30): series sharing a group on
   * one y axis draw stacked, aligned by the flush onto a shared x grid. Only `line | area | bar`.
   */
  stack?: string;
  /**
   * The value axis this series draws on (T27, metadata 1.30). Absent means `left`; the interpreter
   * always materializes it.
   */
  yAxis?: ChartYAxisSide;
}

/** The shared x-axis binding (features/charts.md T9; components/frontend/charts.md). */
export interface ChartXAxis {
  /** The x-value column ref. */
  column: string;
  /**
   * Axis kind (features/charts.md T21): a time axis (epoch values), a numeric `value` axis, or a
   * discrete category axis. Resolved FAIL-CLOSED by the interpreter — an unknown declared kind is
   * not silently read as `time`.
   */
  type: 'time' | 'value' | 'category';
  /** Optional tick/label format id (timestamp formats for a time axis). */
  format?: string;
  /**
   * RESOLVED (interpreter, #111 — never metadata-declared): the x column is a wire `timestamp`,
   * whose FieldValue carries epoch MICROSECONDS; the series pump divides by 1000 so the time
   * axis gets the epoch millis ECharts expects. An int64 x an app populates with millis stays
   * untouched (flag absent).
   */
  microsToMillis?: boolean;
  /**
   * The default trailing window the chart opens on (features/charts.md T22, metadata 1.7) in the
   * AXIS's own units: milliseconds for `time` (the converted unit — see {@link microsToMillis}), the
   * x column's own numeric units for `value`. The metadata grammar is type-aware (`"5m"` for time, a
   * number for value); the interpreter normalizes it to this span. Absent ⇒ the chart shows
   * everything it retains, as it always did.
   */
  rangeSpan?: number;
  /**
   * The SELECTABLE ranges (features/charts.md T24, metadata 1.8) in the same units as
   * {@link rangeSpan}, normalized and de-duplicated by span, in the author's order. Present ⇒ the
   * shell renders a range control offering these plus "All"; absent ⇒ no control, and
   * {@link rangeSpan} is simply the window the chart opens on.
   */
  rangeSpans?: number[];
}

/** The normalized `type: "chart"` view configuration (doc 07; features/charts.md §Metadata). */
export interface ChartViewConfig {
  chartType: ChartType;
  /** Series bindings (or, with `seriesKey`, the per-key series template). */
  series: ChartSeries[];
  xAxis: ChartXAxis;
  /**
   * Optional column that splits one table into N series by distinct value — one series per key
   * (features/charts.md T10), capped by {@link seriesCap}. Best set to the table's **key column**
   * (then each value is one row → a true per-key series). For a non-key column the first row carrying
   * each value is the representative (its track is plotted; group-by aggregation is a follow-up). The
   * cap bounds lifetime-distinct values with no eviction — intended for stable, bounded-cardinality keys.
   */
  seriesKey?: string;
  /** Max distinct series instantiated when `seriesKey` is set (the series cap, T10). */
  seriesCap?: number;
  /** Legend band placement (features/charts.md T13, #117). Default: `bottom`. */
  legendPosition?: 'top' | 'bottom';
  /**
   * Where a view type that DRAWS the region's name itself places it (gauge.md T19, #132, metadata
   * 1.5). Materialized like {@link legendPosition}; today only `gauge` honors it. The name TEXT is
   * deliberately not here — it is chrome, and everything in this config is view CONTENT a rename
   * would diff into a re-adoption (#131 T19); it arrives at runtime via `RegionLabelAccessor`.
   * Optional here and always materialized by the interpreter — the {@link legendPosition} convention.
   */
  titlePosition?: 'top' | 'bottom';
  /** The T16 single-value binding; present iff {@link chartType} is `gauge` and the binding parsed. */
  gauge?: GaugeBinding;
  /** The T18 category→value snapshot binding; present iff {@link chartType} is `pie` (metadata 1.4). */
  pie?: PieBinding;
  /** The T28 rows-as-points options; present iff {@link chartType} is `scatter`. */
  scatter?: ScatterBinding;
  /** The T29 binding; present iff {@link chartType} is `histogram` and the binding parsed (1.30). */
  histogram?: HistogramBinding;
  /** The T31 binding; present iff {@link chartType} is `heatmap` and the binding parsed (1.31). */
  heatmap?: HeatmapBinding;
  /** Axis names (T27, metadata 1.30). */
  yAxes?: { left?: { name?: string }; right?: { name?: string } };
  /**
   * A `chartType` this bundle doesn't know (#123): carried verbatim so the view renders an explicit
   * unsupported-type placeholder NAMING the type — never the old silent default-to-line (the legal
   * N±1 skew case, ADR-0015). When set, {@link chartType} holds the `line` carrier and must not
   * mount a chart.
   */
  unsupportedChartType?: string;
  /** Raw points retained per series — the data-layer ring-buffer bound (features/charts.md T6). */
  historyDepth: number;
  /**
   * Max rendered points after LTTB downsampling. When absent the chart derives it from the panel's
   * pixel width × a density factor (features/charts.md T6); raw retention stays bounded by
   * {@link historyDepth}.
   */
  maxPoints?: number;
  /** Conflation cadence in ms for the bound subscription (features/charts.md T7; default 100). */
  updateCadenceMs?: number;
}
