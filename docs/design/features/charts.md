# Charts

**Phase:** MVP (line, bar, area; candlestick until #274 moved it to the finance panel pack); Phase 2 (catalog grown one tracked type at a time — T2/#122)

## Summary

The chart component wraps Apache ECharts behind the framework's streaming data plane: a
`type: "chart"` view binds chart series to Table columns via metadata, receives the same
`SNAPSHOT`/`DELTA` stream as a grid, and updates series buffers imperatively per animation frame.
Architecture: [../system/05-frontend-architecture.md](../system/05-frontend-architecture.md)
(rendering strategy).

## User stories

- As a trader, I open a price chart on a symbol and see ticks appear in real time without the
  chart re-animating or the window jamming.
- As a user, I zoom into a time range with the mouse wheel and read exact values off a crosshair.
- As an app author, I define a chart view in metadata — no client code. (A candlestick is the finance
  pack's `finance.candlestick` view type, also metadata-only: [packs/finance-candlestick](packs/finance-candlestick.md).)

## Functional behavior

### Chart types

Each chart type's feature spec lives in its own doc under
[`features/charts/`](charts/) — created by the slice that designs the type (#127; plan state
lives in the issues). This doc owns the SHARED behavior plus the catalog. T3/T4/T7/T8/T15
(subscribe, flush, cadence, status, theming) apply to EVERY type; T5/T6/T9–T14 are cartesian. Of T3 and
T4, the subscription and the per-frame flush are shared, while the per-series RING BUFFER and
`appendData` are the cartesian mechanism: gauge, pie and the T30 row-window types (scatter, histogram,
heatmap) read the store's current rows instead and keep no history.
A per-type doc may opt out explicitly — gauge and pie opt out of T5/T6/T9–T14 (no history,
no fan-out, no cartesian chrome, their own binding rules; gauge.md T16 and its dial-label
geometry T19–T20, pie.md T18; scatter, histogram and heatmap take T30's row window instead of T5/T6/T22–T25).
New T-numbers are allocated HERE (globally scoped anchors; allocated: T1–T31, next free: T32):

- T2. The catalog grows **one type per tracked feature** (#122 umbrella): each type is its own
  binding design + validator rules + registry builder + tests + per-type doc, and the
  known-type list is pinned cross-language by the `metadata/vectors/charts` drift fixture.

  | type | binding | phase | spec | issue |
  |---|---|---|---|---|
  | `line` / `bar` / `area` | cartesian (T1) | MVP | [charts/line-bar-area](charts/line-bar-area.md) | — |
  | ~~`candlestick`~~ | moved to the finance pack as the view type `finance.candlestick` (ADR-0045 D9); publish refuses the chart type with a pointer | MVP → pack | [packs/finance-candlestick](packs/finance-candlestick.md) | #55, #274 |
  | `gauge` | **single-value** (one keyed row, one column — T16) | Phase 2 | [charts/gauge](charts/gauge.md) | #123 |
  | `pie` | category→value snapshot (rows-as-slices — T18) | Phase 2 | [charts/pie](charts/pie.md) | #124 |
  | `scatter` | rows-as-points over a row window (T28, T30) | first public release (metadata 1.30) | [charts/scatter](charts/scatter.md) | #280 (supersedes #125) |
  | `histogram` | rows-as-samples, binned (T29, T30) | first public release (metadata 1.30) | [charts/histogram](charts/histogram.md) | #280 |
  | `heatmap` | matrix: rows-as-cells, (x, y) categories → value, over an x-sorted row window (T31, T30) | Phase 2 (metadata 1.31) | [charts/heatmap](charts/heatmap.md) | #126 |

  Stacked series (T26) and a second y axis (T27) are options of `line` / `area` / `bar` (T27 also of
  `scatter`), specified in [charts/line-bar-area](charts/line-bar-area.md).

  Further types on demand (#122); an `echartsOptions` pass-through for exotic one-offs remains
  a later Phase-2 idea, subordinate to typed bindings (governance recorded on ADR-0007). A
  chart type the CLIENT bundle doesn't know renders an explicit **unsupported-chart-type
  placeholder** naming the type — never a silently-empty fallback chart (the legal N±1 skew
  case: new metadata, older bundle; ADR-0015). T-numbers are globally scoped to the charts
  area and stay stable across the per-type split (T1 lives in line-bar-area.md, T16 and the
  dial-label geometry T19–T20 in gauge.md, T17 in packs/finance-candlestick.md, T18 in pie.md, T26–T27 in
  line-bar-area.md, T28 in scatter.md, T29 in histogram.md, T31 in heatmap.md — they remain test-traceability anchors).

### Streaming behavior

- T3. The chart subscribes to its bound table like any view; deltas land in a per-series ring
  buffer in the PanelStore, not in React state.
- T4. The per-window rAF scheduler flushes buffers once per frame using ECharts `appendData` /
  incremental `setOption` with `lazyUpdate: true`; animations are disabled on streaming series.
- T5. Append vs update semantics per series: *append* mode adds points keyed by timestamp
  (time-series); *update* mode replaces the point for an existing key (e.g. live bar chart of
  per-symbol values). Mode derives from the table key vs the series x-binding.
- T6. When a series buffer exceeds its point budget, the PanelStore downsamples with LTTB before
  handing data to ECharts; the raw retained history is bounded by `historyDepth`. The budget is
  `min(maxPoints, 2 × panel pixel width)`: the width sets it, and a view's `maxPoints` caps it on
  every resize, including the one at mount (#341). Without `maxPoints` the width alone sets it.
  Before the first width is known, the budget is `maxPoints`, or `historyDepth` without one.
- T7. Conflated cadence applies as for grids (`updateCadenceMs`, default 100 ms); under overload
  the cadence degrades per D2 but the latest value is never dropped.
- T8. The panel status strip shows live/stale/gap identically to tables (driven by
  `TABLE_STATUS` and connection state).

### Metadata binding

- T9. Series→column binding is declared in view config: each series names `x` and `y` column
  refs (per-type bindings in the type docs — e.g. the gauge's single value, T16), display name,
  and style hints. Bindings are validated against the table schema at metadata publish time, on
  source tables and on virtual tables through their compiled output schema (#272, ADR-0045 D6): every
  bound column must exist; x must be numeric or a timestamp; y numeric; a `seriesKey`
  any type but `bytes` (`ChartColumns`, pinned by `metadata/vectors/charts`).
- T10. Optional `seriesKey` column splits one table into N series dynamically (one series per
  distinct key value), with a configurable series cap.

### Interactions

- T11. Zoom: wheel + drag-select x-zoom and pinch via ECharts `dataZoom`; a reset-zoom control
  appears when zoomed. While zoomed away from the live edge, auto-scroll pauses; a "live" button
  resumes follow mode.
- T12. Crosshair/tooltip: axis-pointer crosshair with per-series value readout using the column's
  declared format (price, compactInt, timestamp).
- T13. Legend: per-series toggle (click to hide/show, dbl-click to solo); legend state, zoom
  range, and follow mode persist in panel view state. The legend renders in its own band at the
  **bottom** of the chart by default, or at the top via `legendPosition: "top"` (#117); whichever
  strip hosts it, the axis labels and zoom slider keep their own bands (#112) — the remaining
  strips re-derive their insets from the chosen position.
- T14. Keyboard: +/- zoom, arrow pan, `L` returns to live edge (Q5).

### X-axis range (#137)

- T21. **Three x-axis kinds, and the third is new.** `time` (epoch values) and `category` (discrete)
  were the only two the option builder could produce; a numeric x now maps to ECharts' **`value`**
  axis. RENDERING an unknown kind stays lenient — it draws as `time`, because a newer minor may
  declare a kind this bundle has not learned (ADR-0015 N±1 skew; the server rejects it at publish,
  and the charts vectors pin that divergence). The **range** does not inherit that leniency: it is
  interpreted in the axis kind's own units, so applying one against a *guessed* kind is how a typo
  becomes a chart that is confidently wrong (`type: "tim"` + `range: "5m"` clipping numeric data to a
  300-second window). An unrecognized kind therefore takes **no range at all**.
  A `category` x remains declarable but is NOT plottable today, and that is a data-plane fact rather
  than an axis one: `PanelStore.series` coerces every x through `toNum` before buffering, so a
  string category never reaches a buffer at all. Slice 1 therefore does not claim category range
  support — it REJECTS a range on a category axis at publish rather than accepting a declaration
  that would do nothing.
- T22. **A default range** narrows what the chart shows to a trailing window of its x axis:
  `xAxis.range`, **metadata 1.7**, type-aware because "range" means something different per kind —
  a DURATION for `time` (`"30s"`, `"5m"`, `"1h"`, `"1d"`), a numeric SPAN for `value`. Validated
  against the axis kind at publish; the client is lenient in the ADR-0015 way (an unparseable range
  is dropped, never a broken chart). It is a **default**, not a constraint: a range longer than what
  the client retains simply draws what exists. `historyDepth` is deliberately NOT publish-validated
  against it — the two are only commensurable when the axis is time AND the sample interval is
  known, which no metadata states.
- T23. **Range and zoom are mutually exclusive, and zoom wins.** An explicit user zoom is the more
  specific act: it CLEARS the active range, and (from #137 slice 2) selecting a range clears the
  stored zoom. Three mechanics make that hold rather than merely being stated:
  - the range clips the **retained points** (`SeriesBuffer`), not the axis. Windowing at the axis
    would window what LTTB had already downsampled from the full retention, so a short range over
    dense history would under-render;
  - the clip is anchored **chart-wide**, at the newest x across all series — not per series. Per
    series, a stalled series would draw its own trailing window at its own old x while the axis
    spanned the union of both, which is not "the last 5 minutes" of anything;
  - zoom persists as **absolute axis values**, not the percentages it used to (a percentage means a
    different window as the data grows, and it would mean a different one again the instant a range
    clip changed the extent — the view would jump when the zoom cleared the range). Legacy
    percentage state is still read, so a saved workspace keeps working.

  The view state stores the range **spec**, never a computed min/max, and distinguishes three
  states: absent (use the metadata default), a spec (explicitly selected), and `null` (**no active
  range** — reached either by zooming away from one or, from T24, by choosing "All"). A
  **programmatic** `dataZoom` dispatch — restoring a saved zoom at mount, or resetting the zoom when
  a range is chosen — must not be mistaken for a user zoom, or every reload would clear the range.
- T24. **The range control** turns T22's default into a choice: `xAxis.ranges` (**metadata 1.8** —
  1.7 is released, and extending a shipped minor would change what it means) lists the selectable
  ranges in the SAME per-kind grammar, and the chart renders a control offering them plus **"All"**.
  Without an All entry a user who picks a range can never get back to the whole retained series
  except by zooming, which is the one gesture that means something else.

  Four rules the control has to obey, none of them cosmetic:
  - **Choosing a range clears the zoom** — the other half of T23's exclusivity — and that means
    resetting the LIVE `dataZoom`, not just dropping the persisted value, or the chart stays visibly
    zoomed inside its new window. The reset rides the same programmatic guard.
  - **Selectable ranges are normalized and de-duplicated by span.** `["60s", "1m"]` are one range;
    the control carries a resolved span, so two labels for one span cannot round-trip. Duplicates
    are a publish error rather than a silently-collapsed list.
  - **A declared `range` must be a member of `ranges`** when both are present, or the control opens
    unable to represent the state the chart is actually in.
  - **A persisted selection that is no longer offered is ignored** (fall back to the declared default,
    else All). Metadata can be republished with a different list; the saved state must not strand the
    control on a value it cannot show.

  It renders in the **shell**, not inside `SolisChart` — a band above the chart, in the panel's
  content host. `SolisChart` returns the element ECharts owns (`echarts.init`, the ResizeObserver,
  the paint counter, the `__scChart` seam and the gauge's measured geometry all hang off it), so the
  control shrinking that box from outside is what keeps the measured band stack (T13/#112/#117) from
  needing to re-derive anything. The chart stays the owner of the range state — it is where a zoom
  clears it and where view state is persisted — and the shell drives it through a stable bridge, the
  same shape as the region-label and history seams. Not rendered for `gauge`/`pie`/unsupported types,
  which skip the cartesian machinery entirely.

- T25. **The window rides the SUBSCRIPTION.** A range is not only a client-side clip: the history read
  (#136) states the window it wants, and changing the range on the client changes what is asked of
  the server. Concretely the transient history subscription carries a **filter** on the history
  table's own time column — `{"col": <orderColumn>, "op": "gte", "values": ["<cutoff>"]}` ANDed with
  an `lte <anchor>`, in the column's WIRE units (epoch micros for a `timestamp`, so an axis span is
  multiplied by 1000 when `microsToMillis` is in force) — rather than relying on "the newest N rows"
  to happen to cover it.

  Five things this has to get right, four of them non-obvious:
  - **The anchor is the newest LIVE x, never the client clock.** The chart is already subscribed to
    the current-value table, so the server's own latest sample is available and no clock-skew
    assumption is needed. That means the first harvest must WAIT for a live row when a range is
    active — `SUBSCRIBED` arrives before the first delta, so harvesting there would have no anchor
    and would silently fall back to an unwindowed read.
  - **The window is FROZEN for the read** (`gte cutoff` *and* `lte anchor`), because it is then
    paged, and a window whose end kept moving would make pages overlap or skip.
  - **Paging is by VIEWPORT OFFSET, not by time slice.** `maxViewportRows` bounds one read
    (`SubscribeMapping.viewport` clamps rather than rejects), so a window wider than the cap needs
    several reads. Slicing by time would lose rows: sort ties break by record key, so samples sharing
    a timestamp across series can be split across a boundary and dropped. The effective page size is
    **detected** from the first page rather than assumed — the client does not know the server's cap,
    and asking for more than it allows would make every subsequent offset skip the difference.
  - **Only a WIDENING re-reads.** Narrowing is already satisfied by the clip, and re-reading would
    blank the chart for a round-trip (a harvest drops its retained rows on restart). A widen keeps the
    rows it has while the deeper read is in flight — unlike a scope or epoch change, which must drop
    them, because those rows are no longer about the same thing.
  - **It applies only when the aggregate orders by the column the chart plots.** `orderBy` and the x
    column are separate in the binding; filtering the one while the chart draws the other would window
    by something the user cannot see.

### Row windows (#280)

- T30. **A chart over a table's current rows states how many it drew.** Scatter (T28) and histogram
  (T29) plot the bound table's CURRENT rows, so their subscription is a row window like the pie's
  (`first: 0`, `last: limit − 1`, `limit` 1..1000, default 1000; the server clamps a window wider than
  its `webui.limits.max-viewport-rows`, default 1000, `SubscribeMapping.viewport`). Unlike the pie's,
  the window is not a ranking (there is no meaningful "top N" of a population), so it is unsorted:
  record-key order. When the table holds more rows than the window, the chart is drawing a subset, and a
  subset drawn without saying so reads as the whole (the pie's "false whole", pie.md T18).

  So the panel shows a **note** whenever the drawing is not the whole population:
  - "*shown* of *total* rows" when the subscription's `totalRows` (`PanelStore.total()`, the population
    after any link filter) exceeds the rows received;
  - "*n* points not drawn" (scatter: a row × series whose coordinate is null, absent or non-finite) or
    "*n* values not counted" (histogram: the same, or a value outside a fixed range).

  The row counts come from the store and the not-drawn counts from the feeds; a scatter with several
  series sums its feeds' counts, so the chart reports ONE note.

  The heatmap (T31) is the third row-window type and the one exception to "unsorted": its window is
  sorted by its `x` column descending, so a population larger than the window loses whole x columns at
  one end rather than cells scattered through the matrix (heatmap.md). Its note's second count reads
  "*n* rows not drawn" — a row with no coordinate, no finite value, or a cell already taken.

  The note renders in the **shell**, as a band below the chart in the panel's content host, for the
  reason T24's range control does: `SolisChart`'s element is the box ECharts owns and measures (the
  #112/#117 band stack), and a band added inside it would have to re-derive every inset. The chart
  computes the counts in its feed and reports them through a callback, the range control's bridge
  shape, and only when the note's text changes. The note is absent when the drawing is the whole
  population.

### Theming

- T15. Chart palettes, axis/grid/text colors, and up/down candle colors come from the active
  color-theme CSS custom properties (`--sc-*` tokens, including `--sc-up`/`--sc-down`); the chart
  re-themes live on theme change without resubscribing. Density theme adjusts paddings and font
  sizes.

## Non-functional notes

- L1 (freshness for streaming series), L3 (input responsiveness — buffer flush is frame-budgeted
  and skipped under pressure per the scheduler), L6 (cadence), R1/R2 (bounded buffers + LTTB,
  multiple charts across 4–8 windows per R10 risk), Q5 (keyboard interactions).

## Metadata/config surface

`type: "chart"` view config per
[../system/07-metadata-schema.md](../system/07-metadata-schema.md): `chartType`, `series[]`
(column bindings, names, styles), `seriesKey`, `historyDepth`, `maxPoints`, `updateCadenceMs`,
`legendPosition` (`"top" | "bottom"`, default `"bottom"` — T13/#117), `series[].stack` (T26) and
`series[].yAxis` with `yAxes` (T27, both metadata 1.30),
`xAxis.type` (`"time" | "value" | "category"` — T21) and `xAxis.range` (metadata 1.7, T22),
axis formats; per-type bindings live in their type docs (the gauge binding + its 1.3
position: [charts/gauge](charts/gauge.md) T16, and the shared top-level `titlePosition`
(`"top" | "bottom"`, default `"bottom"`, metadata 1.5) it is the first type to honor: T19;
the pie binding + its 1.4 position: [charts/pie](charts/pie.md) T18; the `scatter` and `histogram`
blocks, metadata 1.30: [charts/scatter](charts/scatter.md) T28, [charts/histogram](charts/histogram.md)
T29; the `heatmap` block, metadata 1.31: [charts/heatmap](charts/heatmap.md) T31 — one home per rule).
Publish refuses a per-type block on any chart type but its own (doc 16 G2, #343): a `heatmap` block on a
`line` chart would be accepted and ignored. The `scatter` and `histogram` (1.30) and `heatmap` (1.31)
blocks are keys no pre-1.30 document had, so they are refused on a foreign type at every version; a foreign `gauge` or `pie` block is refused from
metadata 1.30, and below it stays accepted and ignored, as it was when those versions were current.
The same fence holds for the cartesian `xAxis`/`series` and the history keys (`seriesKey`, `seriesCap`,
`historyDepth`, `maxPoints`) on a `pie` or `gauge` (#348), which a histogram or heatmap refuses at
every version.
Known chart types are pinned cross-language
by `metadata/vectors/charts` (#122); authoritative schema: doc 07. Contributed `settings` may expose e.g.
follow-mode default. Themes supply token sets consumed per T15.

## Out of scope

- Client-side technical-analysis computation (indicators are server-side virtual-table derives).
- Chart annotations/drawing tools; export-as-image (Phase 2 with CSV export).
- 3D/GL chart types.
