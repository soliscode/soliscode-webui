# Charts

**Package**: `@soliscode/components` (export `SolisChart`).

## Responsibility

The `chart` view type: a thin, disciplined wrapper around Apache ECharts that binds series to
table columns per view metadata, applies streaming updates per frame from data-layer series
buffers, and derives its theme from the token system. It owns ECharts lifecycle and keeps all
high-rate work off React.

## Public interface

```ts
interface SolisChartProps extends PanelHostProps {
  store: PanelStore;
  config: ChartViewConfig;   // chart type, series bindings, history depth (doc 07)
}
interface ChartViewConfig {
  chartType: 'line'|'area'|'bar'|'gauge'|'pie';
    // Cartesian Phase-2 types extend the per-SERIES registry (registerChartType); NON-cartesian
    // types register whole-option builders (registerChartOptionBuilder, #123) — see §Internal.
  series: SeriesDef[];       // { id, column, keyFilter?, axis?, style? }; EMPTY for gauge/pie
  xAxis: { column: string; type: 'time'|'category' };
    // Degenerate {column:'', type:'time'} for gauge/pie (kept required so #111 axis resolution
    // stays total; it no-ops on the empty column — a stated guard).
  gauge?: { keyColumn: string; keyValue: string; column: string; min: number; max: number;
            unit?: string };
    // keyColumn is interpreter-derived from the table's single declared key (not metadata-authored).
    // The T16 single-value binding; present iff chartType === 'gauge' (metadata 1.3).
  titlePosition: 'top' | 'bottom';  // where a self-labelling type draws the region NAME (T19,
    // metadata 1.5, materialized like legendPosition). The name TEXT is deliberately NOT in this
    // config — it is chrome, and everything here is view CONTENT a rename would diff into a
    // re-adoption; see §Where the dial's label TEXT comes from.
  pie?: { category: string; value: string; limit: number };
    // The T18 category→value snapshot binding; present iff chartType === 'pie' (metadata 1.4).
  historyDepth: number;      // points retained per series (N/A for gauge/pie)
}
// View-state schema (Workspace): { zoom?: Range; hiddenSeries?: string[] } — a HIDDEN-list
// (#111): unknown/new series default visible. The pre-#111 `visibleSeries` allowlist is
// dropped on read (a list captured against a transient/re-pointed legend hid every future
// series — a permanently bricked chart); captures intersect the legend's current names.
// Extension point: a per-series builder (template + resolved instance id/name/colour → one series),
// shared by the static path and the seriesKey fan-out.
registerChartType(name: string, builder: ChartSeriesBuilder): void;
```

## Internal design

**Non-cartesian types: a second registry, branched at mount (#123).** The per-series
`registerChartType` builders shape series INSIDE `buildChartOption`'s cartesian scaffold
(grid/axes/legend/zoom) — that seam stays closed and cartesian. Non-cartesian types register
**whole-option builders** in a parallel registry (`registerChartOptionBuilder(type, builder)`);
`buildChartOption` consults it first and returns the self-contained option verbatim (gauge: one
ECharts `gauge` series with min/max/unit from the T16 binding; no grid/axes/dataZoom/legend
members at all — including the #111 legend-hidden-list re-apply, which is skipped for an option
with no legend). `SolisChart` branches at MOUNT, not just option-build: a non-cartesian type
creates no cartesian `SeriesFeed`s (which dereference `xAxis.column`) and instead mounts the
type's feed — for gauge a **`GaugeFeed`**: it reads the one-row store via the existing
`PanelStore.rows()` + `onChange` seam (no new data-layer surface), and flushes the current
value through the same `FlushScheduler` ≤1-`setOption`-per-frame path with the same
paint-pause-while-hidden gating as series feeds (`scPaints` observability included).
`GaugeChart` joins the tree-shaken `echarts.use` set (a bundle-size line item every app pays —
recorded here deliberately).

**The pie is a server-SORTED top-N window (#124).** The second non-cartesian type follows the
gauge's shape with one inversion: its subscription carries `sort: [{value desc}]` + a `limit`
window instead of a filter — membership IS the ranking, so the link filter overlay stays legal
(it scopes the population; it never collides with the pie's own spec, unlike the gauge). A
`PieFeed` reads the windowed rows into keyed `{name, value, itemStyle}` slice data (ChartDatum
widens again) on the same FlushScheduler/visibility path; `PieChart` joins the tree-shaken
`echarts.use` set (bundle line item). **Slice identity is the ROW KEY** (the category is only
the label — T18: duplicate labels render as distinct slices with explicit FEED-assigned
colors: each key holds a first-seen ramp position, departed keys free theirs for entrants
(prune-then-assign, bounded by the window), so concurrent slices stay distinct whenever the
window fits the ramp, and a theme re-init re-colors held positions from the fresh ramp;
ECharts' own palette memoizes by NAME and reshuffles on data order). The option sets `stillShowZeroSum: false` with an
explicit centered no-data state (the default draws an equal-slice pie from all-zero data).
The sort joins the readopt identity **by value** (a serialized sort key beside the serialized
filter — a reference compare of fresh arrays would needs-reload every readopt).

**Scatter, histogram, stacking and the second axis (#280).** Four mechanisms, each on a seam that
already exists:

- *Row-window feeds* (T28–T30). Scatter and histogram read `PanelStore.rows()` on `onChange`, as the pie
  feed does, instead of binding `SeriesBuffer`s: the static cartesian path binds `update`-mode buffers
  keyed BY x (`createSeriesFeeds` → `store.series({mode:'update'})`; `SeriesBuffer.keyed` is a
  `Map<x, y>`), which would merge two rows at one x into one point. `buildChartSubscribeSpec` gains
  their branch, `first: 0, last: limit − 1`, no sort and no filter (the link overlay may add one). A
  scatter feed per declared series emits `{ value: [x, y], name: label }` items, so `ChartDatum` widens
  by that shape; scatter keeps the cartesian scaffold (`registerChartType('scatter', …)`, item tooltip)
  but mounts its own feeds, so it is a third branch at mount beside the `seriesKey` controller and
  `createSeriesFeeds`. The histogram is a whole-option type (`registerChartOptionBuilder`) whose bin
  edges are computed in the feed by a pure `binHistogram(values, { bins, min?, max? })` →
  `{ labels, intervals, counts, notCounted }`; because its category labels change whenever the data
  extent does, the flush needs more than series data, so `SeriesFeed` gains an optional
  `optionPatch()` (the histogram returns `{ xAxis: { data: labels }, graphic: [<the no-data text's
  visibility and theme colour>] }`) that the flush merges into the same single
  `setOption`, and `ChartTarget.setOption` widens to carry it. `ScatterChart` joins the tree-shaken
  `echarts.use` set (a bundle line item every app pays, recorded here as the gauge and pie were); the
  histogram is a `BarChart`, already in the set.
- *The T30 note.* Each row-window feed counts the points it could not draw; the chart sums them
  across its feeds and pairs them with the store's `size()` and `total()` (`createRowNoteReporter`);
  `SolisChart` takes an optional `onRowNote(note | undefined)` callback, which `chart-view` turns into a
  band below the chart in the panel's content host (the range control's shape, T24). The callback fires
  only when the note's text changes, not per frame.
- *Stack alignment* (T26). A series feed carries the stack key it was built from (`stack?: string`,
  the group plus the y axis, from its template; fan-out instances inherit it), and an x/y feed gains
  `alignPoints()`: its retained points inside the clip plus the carry-in point at or before the clip's
  minimum, sorted by x, read from a new `SeriesBuffer.alignPoints()` (not `renderData()`, which has
  already clipped away the carry-in and LTTB-thinned the rest), and `budget()`, the buffer's effective
  render budget. The flush groups feeds by stack key; for a group with any dirty member it reads every
  member's `alignPoints()`, aligns them with a pure `alignStack(members, budget)` (the clip is already applied by each
  member's `alignPoints()`; a union
  grid inside the clip: shared outright on one sampling clock, else a pairwise merge of the sorted
  members; as-of values by a per-member cursor, `null` before a member's
  first point, even thinning to the largest member budget keeping the newest x), consumes every
  member's dirty flag, and sends each member's aligned array. Unstacked feeds take the existing path
  untouched. The per-flush cost is benchmarked at demo-system's size (line-bar-area.md T26 §Cost). A member evicted from the fan-out leaves the
  group at the next flush; `syncLiveSeries` already re-windows and flushes every survivor, so the
  group realigns in that same synchronous flush.
- *The second axis* (T27). The per-series builders gain the template's axis and set `yAxisIndex: 1` for
  `right`; `buildChartOption` emits `yAxis` as an array, `[left]` or `[left, right]`, the right one with
  `splitLine: { show: false }`, each with `scale: false` when it carries a stack group, and an axis
  `name` with its band in the grid's top inset only when one is declared. The stacked line/area
  builders add `step` (T26).
- *Client guards* (scatter.md, histogram.md §Mechanism and guards). `interpretChartConfig` learns
  `scatter` and `histogram` in `CHART_TYPES`, a `v130` gate in `SchemaGates`, and the clamps. Refused
  config is closed off at ONE site, the interpreter: for a scatter or a histogram it does not carry
  `seriesKey`, `seriesCap`, `maxPoints`, `xAxis.range` or `xAxis.ranges` into the `ChartViewConfig`, and
leaves `historyDepth` at its default (a required field, read by nothing on these types)
  (and a histogram no `series` or `xAxis.column` either). Guarding each consumer instead would have
  to find every reader of `config.seriesKey`, and there are at least five: the controller
  (`solis-chart.tsx`), the `seriesCap` window (`buildChartSubscribeSpec`), `buildChartOption`'s
  `isSeriesKeyed` (which emits no static skeletons, so the chart would be blank), `chartHistoryBinding`
  (`interpreter.ts`), and the link overlay's `repoint` skip (`chart-view.tsx`). The vectors pin it
  (`seriesKeyAbsent`, `xAxisRangeSpansAbsent` on the refused cases). Separately, the range control's
  exclusion (`chart-view.tsx`, today gauge and pie) covers scatter and histogram, and the histogram
  joins `isNonCartesian`, since both are decided by type rather than by config.

**The heatmap (#126, heatmap.md T31)** rides the histogram's seams and adds none of its own beyond the
type:

- *Subscription.* `buildChartSubscribeSpec` gains a heatmap branch: the T30 row window
  (`first: 0, last: limit − 1`) with `sort: [{ column: x, dir: 'desc' }]`, the pie's sort-carrying spec,
  so the sort joins the readopt identity by value exactly as the pie's does. A dropped binding has no
  `x` to sort by and takes the histogram's default, an unsorted 1000-row window; the binding appearing
  or vanishing therefore changes the spec, which readopt compares.
- *Feed.* `createHeatmapFeed` reads `PanelStore.rows()` (window order: `rows()` sorts by window index)
  into a pure `buildHeatmapMatrix(rows, binding, locale?)` →
  `{ xLabels, yLabels, cells, notDrawn, lo, hi }`, where a cell is
  `{ name: "<x> · <y>: <raw>", value: [xi, yi, colourValue, raw] }`: category indices (so equal-looking
  labels stay distinct), the value clamped into a fixed scale for the colour, and the raw `finiteOf`
  value. The first DRAWABLE row in window order wins a shared (x, y); later rows count in `notDrawn`.
  Its `optionPatch()` carries both axes' `data`, the `visualMap` `min`/`max`, its end labels (`text`,
  the unhalved `[high, low]`: with `calculable: false` ECharts draws no values on a key otherwise) and
  its theme colour
  (`inRange: { color: [<first series colour>], colorAlpha: [0.15, 1] }`, from a token thunk like the
  pie's), and the no-data `graphic` toggle — on every paint, so a re-init re-supplies all of it.
- *Category kinds.* `HeatmapBinding` carries `xKind?`/`yKind?` (`'timestamp' | 'decimal' | 'int64'`,
  else absent), set by `chart-view` from the SUBSCRIBED schema (`TIMESTAMP_COLUMN_TYPE`, and new
  `DECIMAL_COLUMN_TYPE` and `INT64_COLUMN_TYPE` beside it in `@soliscode/connection`, each pinned to the
  generated `ColumnType` by a test), re-derived from the retained schema on a
  readopt, beside the #111 `microsToMillis` amendment; a change re-renders. The interpreter does not
  set them. An int64 or timestamp category outside the safe-integer range (|v| ≥ 2^53) is not drawn.
  Only a `decimal` axis reads a string as a number, by `canonicalDecimal` identity and
  `compareCanonical` order, both exact over the whole decimal range (no double on either path).
- *Option.* `registerChartOptionBuilder('heatmap', …)`: two category axes (`yAxis.inverse`), a
  `heatmap` series, a continuous `visualMap` on the right (`dimension: 2`, `calculable: false`), an
  item tooltip on a function formatter that HTML-encodes the cell's name itself with `tooltipText`,
  the encoder the pie and histogram tooltips share (a function formatter's return value is inserted
  as raw HTML; a `{b}` string template would read `$` or `{c0}` in a label as template syntax, #349).
  `HeatmapChart` and `VisualMapContinuousComponent` join the tree-shaken `echarts.use` set (bundle
  line items every app pays).
- *Guards.* Every client site keyed on the type (`git grep -n "'histogram'" -- 'client/packages/*/src/*.ts*'`
  on main lists them): `heatmap` joins `CHART_TYPES` (the charts vectors pin the list) and the
  `ChartType` union, a `v131` gate, `isNonCartesian` at mount, the interpreter's refused-key site (as
  histogram: no `series`, `xAxis.column`, `seriesKey`, `seriesCap`, `maxPoints`, range), the range
  control's exclusion, BOTH note sites — `chart-view`'s `rowWindowType` (now a `ROW_WINDOW_TYPES` set,
  which renders the band) and `SolisChart`'s note gate (which feeds it; a pure `noteReporterFor(chartType, …)`) — and the
  app-schema `SUGGESTIONS.chartTypes`. The T30 note's `kind` gains `'rows'` ("*n* rows not drawn"); a
  `chart-view` test pins the band site (it calls the chart's `onRowNote` by hand: `SolisChart` does not
  mount under jsdom) and a `noteReporterFor` test pins the gate site for `heatmap`, so reverting
  either fails a test.

Server side, every chart rule now lives in `ChartRules` beside `ChartColumns`: `validateChart` and the
x-axis range, `legendPosition`, `titlePosition`, gauge and pie rules moved there with the 1.30 ones, and
`MetadataValidator` builds one in a line. `MetadataValidator.java` was 1994 lines against Checkstyle's
`FileLength` limit of 2000 and is 1647 after the move. The stack, `yAxis` and `yAxes` checks run for
every chart type, before the gauge and pie returns.

**The gauge subscription is a server-filtered one-row window.** `keyFilter` is a client-side
`PanelStore.series()` binding option and CANNOT scope a subscription; an unfiltered
`first:0,last:0` window is the first row in record-key order — for the demo's `cpu` table that
is `cpu0`, never `total` (the #123 design-review blocker). The gauge subscribe spec therefore
carries the server-evaluated membership filter (`SubscribeSpec.filter`, the grid's
`{"v":1,"all":[{col,op:'eq',values:[keyValue]}]}` wire shape) on the table's **single declared
key column**, viewport `[0,0]` — the validator guarantees single-column keys for gauge tables,
so the key→column derivation is unambiguous. The interpreter still emits the degenerate
`xAxis: {column: '', type: 'time'}` for gauge configs (`resolveAxisUnitsFromSchema` no-ops on
the empty column — a stated guard, not an accident). Because the filter is now
correctness-critical, the two code paths that mutate it are bound by contract (#123 review
round 2): the readopt comparison is **extended to include `filter`** (today it compares only
`last`/`cadenceMs` — a re-pointed binding would silently keep the old row's live channel), and
BOTH link overlay reactions (`consumes[].reaction: "filter" | "resubscribe"`) are
**rejected at publish for gauge views** (the link coordinator treats them as one overlay path
that REPLACES the filter wholesale — either would resurrect the first-row-in-key-order failure
through the side door; a single-value dial has no scope to re-point).
Independently, `GaugeFeed` **matches the bound row** (key-column value equals the binding's
`keyValue`) rather than trusting position — any filter divergence degrades to the
awaiting-value state, never to a plausible-looking wrong number. An unknown `chartType`
survives interpretation as `unsupportedChartType?: string` on the view model (the normalized
`chartType` union stays closed) so the placeholder can NAME the type instead of reproducing
the old silent line coercion. The persisted view-state re-applies (`hiddenSeries` legend
select AND the `zoom` dataZoom dispatch) are both skipped for optionless non-cartesian types —
a reused view id's stale state must not dispatch against components the option doesn't have.

**Instance lifecycle.** One ECharts instance per chart panel, created in a `useEffect` on mount
(`echarts.init(el, themeName, {renderer:'canvas'})`) and disposed on unmount. The instance is
held in a ref; React renders only the container div and chart chrome (legend toggles, status
strip). Tree-shaken ECharts imports (`echarts/core` + used charts/components only) keep bundle
size bounded.

**Time-axis units (#111).** Wire `timestamp` FieldValues are epoch MICROSECONDS; ECharts' time
axis expects epoch millis. The interpreter resolves `xAxis.microsToMillis` (never
metadata-declared) when a `time` x-axis binds a DECLARED `timestamp`-typed column, and the
series pump divides x by 1000. A virtual table has no declared columns, so `chart-view` falls
back to the SUBSCRIBED schema: an unresolved time axis whose runtime x column is a timestamp
amends the config and re-inits the chart. An `int64` x column an app populates with millis is
never converted. Any future zoom-clipping range handed to a SeriesBuffer must be in CONVERTED
(millis) units.

**Series binding.** On mount the wrapper reads `config.series`, requests a buffer + per-feed `dispose`
per series from the PanelStore (`store.series({column, keyFilter, depth: historyDepth})`), and builds
the base option via the chart-type builder: axes, series skeletons, `animation:false` on all
streaming series, tooltips/dataZoom per config. For a `seriesKey` fan-out the wrapper's controller
**evicts** a value's feeds (via that `dispose`) only when **no** loaded row carries it — bounding the
live series for a churning key set. True group-by (issue #55): when a value's *representative* row leaves
but another loaded row still carries it, the value **re-points** to that survivor in place — the ECharts
series id is unchanged, so it stays registered (no `replaceMerge` churn); only its append buffer restarts
from the new representative. An eviction (no carrier left) removes the value's ECharts series: the
wrapper re-applies the live series set with `setOption(..., { replaceMerge: ['series'] })` (which drops
absent ids) and immediately re-windows + flushes the survivors, so there is no blank frame.

**Candlestick and its volume pane: moved to the finance pack (#274).** The core chart no longer has a
`candlestick` type, an `ohlc`/`volume` series binding, an OHLC or volume feed, or theme up/down colours
(ADR-0045 D9). The pack's `finance.candlestick` draws OHLC bars and a single-series volume pane with its
own ECharts instance, on the public panel contract only, reading the shell's chart theme through
`ctx.theme.echarts()` ([features/packs/finance-candlestick](../../features/packs/finance-candlestick.md)).
A document still naming `chartType: "candlestick"` is refused at publish; an older one reaching the
client shows the unsupported-chart placeholder, which names the new view type.

**Streaming update path.** The wrapper registers a flush callback with the store (riding the
same per-window rAF scheduler — see [data-layer](data-layer.md)); per frame, for each dirty
buffer it calls `setOption({series:[{id, data: buf.renderData()}]}, {lazyUpdate:true,
notMerge:false})`. For long append-only series (historical backfill, dense scatter) it uses
`appendData` instead, avoiding re-supplying the whole array. Animations stay disabled on
streaming series; one `setOption` per frame per chart maximum — updates between frames coalesce
in the buffer.

**Visibility gating.** Chart panels open **keep-alive** (the layout opens them with Dockview
`renderer: 'always'`, so they stay mounted — and subscribed, preserving zoom — when their tab/group is
hidden, instead of the default unmount-on-hide). The wrapper takes the panel host's `visibility` handle
(layout-manager.md; sourced from Dockview's per-panel `onDidVisibilityChange`) and **pauses painting
while hidden**: it stops requesting flushes, so no `setOption` runs. The buffers keep accumulating in
the meantime — the data-layer feeds pump on every store notify independently of the chart's paint (and
for a `seriesKey` view, per-key feeds are still instantiated while hidden so late keys aren't missed).
On re-show the chart re-measures, re-registers series, and flushes once to catch up. The wrapper also
throttles the **store** to the 1 Hz keep-alive cadence while hidden (`PanelStore.setKeepAlive`,
data-layer.md), so a hidden chart's deltas coalesce at ~1 Hz (an append series coarsens to ≈1 point/sec
for the hidden span) instead of every frame; becoming visible flushes the store's pending batch at once
so the catch-up paints current data. The chart's own `FlushScheduler` (one coalesced `setOption`/frame)
and its store both ride the shared per-window `FrameScheduler` (data-layer.md) — the chart contributes
two cohort members (store flush + paint), so under sustained over-budget load its paint cohort-skips
with every other panel (D2), the paint trailing its store flush by at most a frame (invisible — the data
is already buffered).

**Downsampling handoff.** LTTB downsampling lives in the data layer's `SeriesBuffer`, not here:
the buffer downsamples raw points to ≈ 2× the panel's pixel width, capped by `maxPoints`
(features/charts.md T6), and `renderData()` returns the render array. The wrapper feeds width
changes (`resize`) back via `buf.setWindow(widthPx)` and zoom ranges via `buf.setClip(range)`, so
zooming re-downsamples from raw retention. ECharts'
`sampling:'lttb'` option is left **off** — downsampling once, upstream, keeps `setOption`
payloads small.

**Theming.** `@soliscode/theme` exposes `deriveEChartsTheme(resolved): EChartsThemeObject` mapping
the **concrete-resolved semantic** tokens (`--sc-color-bg`, `--sc-up`, `--sc-down`, text/grid/axis
colors, the `--sc-ref-series-*` categorical palette, density-derived font sizes) into an ECharts
theme registered as `sc-active` (theme-engine.md resolves the `var()` graph to concrete values for
ECharts, which can't read `var()`). On theme switch the theme engine emits a change event; the
wrapper disposes and re-inits with the new theme (ECharts themes are init-time), restoring option +
zoom from view state — accepted cost, themes switch rarely.

**Resize handling in Dockview.** A `ResizeObserver` on the container (Dockview panel resize,
splitter drags, floating-group changes) calls `chart.resize()` coalesced to the next rAF; width
changes also update the buffer's downsample budget. Resize is skipped while the panel is hidden (a
0-size pane), and the panel host's `visibility` gates flushing (see Visibility gating above).

## Interactions

- [data-layer](data-layer.md): `SeriesBuffer` per series; flush scheduling; `status()` for the
  stale overlay.
- [theme-engine](theme-engine.md): token-derived ECharts theme + change events.
- [layout-manager](layout-manager.md): panel host contract (mount, visibility, resize,
  view-state get/set for zoom and series visibility).
- [settings-framework](settings-framework.md): chart-scope settings (e.g. point limits) via the
  settings accessor.
- Protocol (indirect): subscriptions/queries for history backfill via the store.

**Where the dial's label TEXT comes from (#132).** Not from `ChartViewConfig`: a view title is
CHROME (#131, layout-and-windowing T19), excluded from the view-content diff so a rename never
re-adopts or badges a panel. Putting the resolved name in the config would drag it straight back
into that diff — and leaving it out of the diff while reading it from the config would strand the
canvas label on the mount-time name after a live rename. It therefore arrives as a **runtime
seam**, the same one the framework caption uses. The panel mount hands each leaf a
**`RegionLabelAccessor`**:

The interface is declared once, on `PanelHostProps`
([layout-manager.md](layout-manager.md) §Internal design): `get()` + `onChange(repaint)` +
`claim()`. `onChange` fires for **any** change the consumers must react to — the resolved name
changing AND a claim being taken or released — so the caption re-evaluates its hidden mode from
the same single subscription it already uses for its text, with no second channel and no polling.

`get()` is the RESOLVED name, not a raw title lookup — it encapsulates the same three rules the
caption obeys, so the drawn label and the hidden caption cannot disagree: (a) **multi-view only**
(a single-view panel resolves `undefined`, so a lone gauge never draws an inert view title its tab
already carries — T15); (b) **declared only** (blank / non-string / absent ⇒ `undefined`); and
(c) **hold-last** (a leaf gone from the live model keeps its last resolved name rather than
blanking, T19 — a badged panel must not lose the label off its running dial any more than it loses
its accessible name). The accessor is built ONCE per leaf and handed to both consumers; nothing
downstream re-derives the name from the model. The chart view threads it into `SolisChart`, and
`GaugeFeed` takes `get` as a **thunk** — the `getPalette` pattern the pie feed already uses
(#124). The repaint hook is the feed's existing `setWindow(widthPx)`: it already re-reads state and
marks the feed dirty, and it is the only input carrying the pixel width the truncation bound needs,
so one call refreshes the name and its bound together (no new `SeriesFeed` method). On a live
rename the chrome repaint fires, the chart calls `setWindow(el.clientWidth)`, the feed re-emits its
datum with the new `name`; the hidden caption updates on the same tick from the same accessor, so
the two can never disagree. No config change, no readopt, no reload badge. The chart holds
`regionLabel.claim()` for as long as it actually draws the dial and releases it when it renders an
error or placeholder instead — which is what un-hides the caption in those states.

**Long names must truncate (#132).** Canvas text has no CSS ellipsis, and ECharts does not bound
it by default: measured at a 240px-wide region, a 38-character process name renders x 7..235 —
flush against both edges, and past them for a longer name or narrower region. The label therefore
carries `overflow: 'truncate'` with an explicit pixel `width` and an `ellipsis`. The width is
geometry-derived (gauge.md T20): `min(0.85·W, 1.4·r)` for a bottom label, whose free span runs only
between the arc's endpoint tips, and `0.85·W` for a top label, which sits clear above the arc. A
flat 85% of the region would exceed the bottom label's free span at every shape measured (527px vs
~118px at 620×190) and let a long name overprint the arc ends —
which measures 25..217 with a trailing `…` on the same input — the canvas equivalent of the DOM
caption's `text-overflow: ellipsis`. Since only the feed knows the current pixel width (it receives
it on `setWindow`), the bound rides the DATUM's own title override (`GaugeDataItemOption.title`,
verified to truncate identically) rather than the static series option, so it re-bounds on resize
with no rebuild. The untruncated name stays available as the region's accessible name on the hidden
caption — nothing is lost, unlike a bare visual clip.

**Gauge dial label + geometry (#132, gauge.md T19–T20).** The dial's name rides the series' own
`title` (its text comes from the datum's `name`, so `GaugeFeed` emits `{name, value}` instead of a
bare number) at `title.offsetCenter: [0, '80%']` for a bottom label and `[0, '-108%']` for a top
one — centered on the dial's vertical axis by construction (x offset 0). Its colour and size come
from the theme through `deriveEChartsTheme`, which gains a `gauge: { title: { color, fontSize } }`
entry — ECharts themes style BY SERIES TYPE, and the option builder signature
(`(config) => EChartsOption`) carries no theme argument, so widening the builder for one type
would be the larger change. Without that entry the label would silently inherit ECharts' own
defaults (`color: secondary`, `fontSize: 16`), which is the wrong colour in dark mode. The font
size matters twice over: it is an input to BOTH the clearance measurements and the truncation
bound, so the theme's density-axis size is what the measured guard must render with (the reported
bounds assume 13px, the normal-density `--sc-font-size`). The dial renders at `radius: '88%'` with
`center: ['50%','46%']` (bottom) or `['50%','56%']` (top), and plain `['50%','50%']` when the
region has no name — and that split is precisely why the geometry is NOT emitted by the option
builder. `ChartOptionBuilder` sees only `config`, while "does this region have a name" is runtime
state that can flip mid-life (a title added or removed by a live `METADATA_UPDATE`, or a claim
released when the dial falls back to an error). The builder therefore emits the **unlabelled**
geometry as its static base, and the same runtime path that supplies the name applies the labelled
geometry as a series patch (`setOption` on the gauge series' `center` + `title.offsetCenter`) —
at mount and on every change, so the two can never disagree and no case is left rendering
label-geometry with no label, or vice versa. One place owns everything the name affects. These constants are MEASURED, not chosen: ECharts' defaults (`radius: '75%'`,
centered, arc `225°→-45°`) leave 53px above and 93px below the arc at the demo's ~380×390 dial
plus a dead 90° wedge beneath it, and the values above were checked at 380×390, 620×190 and
240×430 for arc clipping, label clipping, and collision with the readout and tick numbers. Because they are geometry, the guard is a **measured** test — and it must measure what
production renders, which is the **canvas** renderer (`echarts.init(..., { renderer: 'canvas' })`),
where there are no DOM nodes to read and asserting the option's own constants would only assert the
code against itself. The honest source is zrender's scene graph, which survives the canvas
renderer: `chart.getZr().storage.getDisplayList()` with `el.getBoundingRect()` yields the rendered
arc, title and detail rects, reachable through the `__SC_CHART_DEBUG` seam the gauge e2e already
uses. That makes "title rect inside the container, disjoint from the detail rect, arc unclipped"
assertable at each measured shape — and it is what would catch an ECharts upgrade moving these
defaults out from under T19/T20. The framework caption for that leaf goes visually hidden rather than absent, keeping the
region's accessible name (layout-and-windowing.md T20).

## Failure modes

- **Unsupported chart type** (#123): a `chartType` this bundle has no builder for renders an
  explicit placeholder card naming the type — never the previous silent default-to-`line`
  (which drew an empty cartesian chart for a gauge config under legal N±1 metadata skew,
  ADR-0015). The `metadata/vectors/charts` fixture pins this observable behavior client-side
  (the server rejects unknown types at publish — the divergence is deliberate defense depth).
- **Pie no-data / degenerate values** (#124, T18): an empty window — or one whose every value
  is zero/non-finite — renders the explicit centered no-data state (`stillShowZeroSum: false`;
  the ECharts default draws N equal slices from all-zero data, a confident chart of nothing).
  A single zero/non-finite value keeps its slice at zero angle. A non-finite value in the sorted
  value column is ORDERED rather than fatal (the comparator used to throw — #128, closed by #135).
  A `NaN` ranks beside `null` (view-engine.md §Order) and sinks to the bottom of the descending
  top-N; an `+Infinity` legitimately ranks FIRST and would hold a slot at zero angle, so a ranked
  window's source should not emit infinities.
- **Gauge awaiting/never-arriving value** (#123, T16): before the first datum — or forever, if
  the bound `keyValue` matches no row (a data-plane fact publish validation cannot see) — the
  dial renders the explicit awaiting-value state (no needle, em-dash label), distinguishable
  from both a real 0 and a live reading. The standard stale overlay/age badge applies on
  top, exactly as for cartesian charts.
- Source stale/gap: chart keeps last-rendered series with the standard stale overlay + age badge; on a
  gap re-snapshot the wrapper arms the store (`beginResnapshot`) and commits on the re-`SUBSCRIBED` echo
  (`commitResnapshot`) — the store's atomic swap `clear()`s every live `SeriesBuffer` before applying the
  new epoch, so the chart redraws with no partial mixed-epoch series (data-layer.md §Re-snapshot epoch
  swap). A `seriesKey` fan-out then reconciles on the next notify (departed keys evicted, new keys added).
- Buffer overflow vs `historyDepth`: ring buffer drops oldest raw points (by design); zoom
  beyond retention shows a truncation hint.
- Out-of-order points in an **append** series: append mode's contract is a **monotonic time series**.
  A point at the same `x` as the newest replaces its value (last-writer-wins); a point at an **older**
  `x` is **out of contract and dropped** — not applied — so it can neither clobber the newest point nor
  regress the axis (both of which the earlier `x <= last.x` behavior did), and the ascending-x invariant
  LTTB requires is preserved. Dropped points are **counted** (`SeriesBuffer.outOfOrderDrops`, rolled up
  by `PanelStore.outOfOrderDrops()`), so a non-monotonic feed is observable rather than silently lossy;
  surfacing that count as a `client.chart.*` metric is a follow-up. Ordered *insertion* (preserving an
  out-of-order observation) is a different contract — mutable history / backfill — deferred until a
  genuinely out-of-order-but-valid feed needs it.
- Store reuse across an additive readopt: a chart config change (new series/axis/colours) disposes and
  re-subscribes the **same** `PanelStore`, so `PanelStore.dispose()` returns the store to a clean,
  reusable state rather than only tearing down. It resets the scheduling flags — a stale
  `scheduled`/`keepAlive` otherwise froze a chart hidden across the readopt — and **re-arms** any still-
  pending batch (or committed re-snapshot/repoint) so the reused store always flushes it. Crucially it
  does **not** drain into `byKey`: the re-arm is async, so the flush runs after the readopt re-subscribes
  and flows **through** the rebuilt series pump (applying the append-ordering rule above), rather than
  bypassing it and re-seeding a regressed point (data-layer.md §keep-alive).
- WebGL/canvas context loss: ECharts re-init on `contextlost`-equivalent error, restore from
  view state; counted in error telemetry.
- Misconfigured binding (unknown column): panel renders error state at mount, never throws into
  the dock tree (caught by the panel error boundary, see [app-shell](app-shell.md)).

## Performance notes

L3/R2: ≤ 1 `setOption` per chart per frame, `lazyUpdate:true`, animations off, downsampled
payloads ≈ 2× pixel width (capped by `maxPoints`) regardless of raw rate; canvas renderer. L6: visual cadence follows
the shared scheduler (D2 cohort skipping applies to charts too). R1: raw retention bounded by
`historyDepth`; render arrays reused. Contributes to `client.long_frames`, `client.freshness`.

## Testing notes

Pie (#124): unit tests drive the option builder (slice keying/labels/colors, zero-sum-off,
no-data state, forbidden percentages) and the `PieFeed` against a scripted `PanelStore`
(window churn: enter/leave/re-rank re-shapes the slice array; duplicate labels stay distinct);
the vectors fixture re-points the unsupported-type case to `not-a-chart` and adds the pie
cases; the demo-system e2e asserts the top-N panel per VIEW (≥1 slice, the set survives two
sample ticks).

Gauge dial label (#132): the option BUILDER is pinned only for what it actually owns — the
unlabelled static base (`radius`, the plain `['50%','50%']` centre, no title placement), since
labelled geometry is runtime state it cannot see. The labelled `center` + `title.offsetCenter` for
`titlePosition` top / bottom / defaulted, and the transitions (a name added or removed mid-life
re-patching the series, a claim released restoring the unlabelled geometry), are pinned at the
runtime/feed level against a live chart; likewise the feed's `{name, value}` datum and its label
thunk (a rename re-emits with the new name through the existing `setWindow` hook, no config
change), and the caption's hidden mode (zero height, `role`/`aria-labelledby` still wired,
re-evaluated from the same `onChange` on claim and release, and VISIBLE again when the dial
renders an error or placeholder). Geometry is guarded by a **measured**
test — render at the three shapes the design measured (380×390, 620×190, 240×430), read back the
rendered arc/label/readout bounds and assert no clipping and no collision — because canvas text
has no DOM node to assert on. The same measured test pins **truncation**: a long name at a narrow
region renders with a trailing ellipsis inside the region (against the unbounded default, which
measures flush to the edges), the bound rides the datum's title override, and a resize re-bounds
it without a rebuild. Cross-language: `metadata/vectors/charts` gains the 1.5 cases —
accepted top/bottom, a rejected enum value the client falls back to `bottom` for, and the 1.4
fence (declared below 1.5 ⇒ server rejects, client ignores the field and uses `bottom`).

Gauge (#123): unit tests drive the whole-option builder (min/max/unit, awaiting state, clamp
label) and the `GaugeFeed` against a scripted `PanelStore`; the `metadata/vectors/charts`
fixture is consumed by `charts-vectors.test.ts` (client: parsed `chartType`/gauge binding or
the unsupported-type placeholder) and `ChartsVectorTest.java` (server accept/reject) — the
panels-fixture precedent. The demo-system e2e scopes per VIEW (`.sc-panel-view[data-view=…]`)
— the Gauges panel is the demo's first multi-view panel, and the first-`__scChart`-under-panel
helper would read the wrong view.

Unit: option builders (config → option snapshot), buffer→setOption coalescing with a fake rAF,
theme derivation from a token fixture. Visual regression in `dev-harness` via Playwright
screenshots per chart type × theme × density. Perf: simulator-fed line chart at C5-scale tick
rate asserting frame budget; resize-storm test (continuous splitter drag) asserting no layout
thrash.
