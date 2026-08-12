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
  chartType: 'line'|'area'|'bar'|'candlestick'|'gauge'|'pie';
    // Cartesian Phase-2 types extend the per-SERIES registry (registerChartType); NON-cartesian
    // types register whole-option builders (registerChartOptionBuilder, #123) — see §Internal.
  series: SeriesDef[];       // { id, column, keyFilter?, axis?, style? }; EMPTY for gauge/pie
  xAxis: { column: string; type: 'time'|'category' };
    // Degenerate {column:'', type:'time'} for gauge/pie (kept required so #111 axis resolution
    // stays total; it no-ops on the empty column — a stated guard).
  gauge?: { keyColumn: string; keyValue: string; column: string; min: number; max: number; unit?: string };
    // keyColumn is interpreter-derived from the table's single declared key (not metadata-authored).
    // The T16 single-value binding; present iff chartType === 'gauge' (metadata 1.3).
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

**Volume sub-chart (candlestick).** A candlestick series with a `volume` column renders a paired
volume bar in a second grid below the candles (features/charts/candlestick.md T17). `buildChartOption` switches to a
dual-grid layout (candles on grid 0, volume on grid 1) with a shared `dataZoom` and a linked
`axisPointer`; the volume bar is a `bar` series on `xAxisIndex/yAxisIndex 1` whose id is the series id
in a reserved (NUL-namespaced) `volumeSeriesId` — collision-proof against a fanned candle id, which is a
raw data value — fed by a `VolumeFeed` that binds the volume + open + close columns
(`update` mode) and emits `[x, volume, dir]` (dir `1` = up when close ≥ open, `0` = down). Each bar is
**tinted up/down** by that direction via a per-bar `itemStyle.color` on the volume series, using the
theme's bullish/bearish colours (`chartUpDownColors`, resolved at build so it re-themes on a switch), so
a volume bar matches its candle (issue #55). **At most one volume pane** is supported (`volumeTemplate` is
the single decision point shared by the option builder, the feeds, and the runtime registration): volume
renders only for the FIRST `volume`+`ohlc` template, and for a `seriesKey` chart only when the fan-out is
single-key (`seriesCap === 1`). A multiple-candle or multi-key candlestick would overlap its volume bars on
the one shared grid — and the candles themselves already overlap — so the extras are suppressed rather than
given a false-correctness layout (stacked/grouped/per-key sub-grids); a real multi-volume layout is deferred
behind a real OHLC source (issue #55). The `seriesKey` single-key fan-out registers its candle + a paired
volume bar (the wrapper's `seriesSkeletons` emits both) fed by a `VolumeFeed`, evicted/re-pointed with the key.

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
the buffer downsamples raw points to ≈ 2× the panel's pixel width and `renderData()` returns the
render array. The wrapper feeds width changes (`resize`) and zoom ranges back via
`buf.setWindow(widthPx, range?)` so zooming re-downsamples from raw retention. ECharts'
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

## Failure modes

- **Unsupported chart type** (#123): a `chartType` this bundle has no builder for renders an
  explicit placeholder card naming the type — never the previous silent default-to-`line`
  (which drew an empty cartesian chart for a gauge config under legal N±1 metadata skew,
  ADR-0015). The `metadata/vectors/charts` fixture pins this observable behavior client-side
  (the server rejects unknown types at publish — the divergence is deliberate defense depth).
- **Pie no-data / degenerate values** (#124, T18): an empty window — or one whose every value
  is zero/non-finite — renders the explicit centered no-data state (`stillShowZeroSum: false`;
  the ECharts default draws N equal slices from all-zero data, a confident chart of nothing).
  A single zero/non-finite value keeps its slice at zero angle. The value column's finiteness
  is a SOURCE contract (#128 — the engine's sort comparator throws on NaN on the ingest path).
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
payloads ≈ 2× pixel width regardless of raw rate; canvas renderer. L6: visual cadence follows
the shared scheduler (D2 cohort skipping applies to charts too). R1: raw retention bounded by
`historyDepth`; render arrays reused. Contributes to `client.long_frames`, `client.freshness`.

## Testing notes

Pie (#124): unit tests drive the option builder (slice keying/labels/colors, zero-sum-off,
no-data state, forbidden percentages) and the `PieFeed` against a scripted `PanelStore`
(window churn: enter/leave/re-rank re-shapes the slice array; duplicate labels stay distinct);
the vectors fixture re-points the unsupported-type case to `not-a-chart` and adds the pie
cases; the demo-system e2e asserts the top-N panel per VIEW (≥1 slice, the set survives two
sample ticks).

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
