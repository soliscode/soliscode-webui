# Charts

**Phase:** MVP (line, bar, area, candlestick); Phase 2 (catalog grown one tracked type at a time — T2/#122)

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
- As an app author, I define a candlestick view in metadata — no client code.

## Functional behavior

### Chart types

Each chart type's feature spec lives in its own doc under
[`features/charts/`](charts/) — created by the slice that designs the type (#127; plan state
lives in the issues). This doc owns the SHARED behavior plus the catalog. T3/T4/T7/T8/T15
(subscribe, flush, cadence, status, theming) apply to EVERY type; T5/T6/T9–T14 are cartesian.
A per-type doc may opt out explicitly — gauge and pie opt out of T5/T6/T9–T14 (no history,
no fan-out, no cartesian chrome, their own binding rules; gauge.md T16 and its dial-label
geometry T19–T20, pie.md T18). New T-numbers are
allocated HERE (globally scoped anchors; allocated: T1–T24, next free: T25):

- T2. The catalog grows **one type per tracked feature** (#122 umbrella): each type is its own
  binding design + validator rules + registry builder + tests + per-type doc, and the
  known-type list is pinned cross-language by the `metadata/vectors/charts` drift fixture.

  | type | binding | phase | spec | issue |
  |---|---|---|---|---|
  | `line` / `bar` / `area` | cartesian (T1) | MVP | [charts/line-bar-area](charts/line-bar-area.md) | — |
  | `candlestick` | cartesian + OHLC quad (+ volume pane) | MVP | [charts/candlestick](charts/candlestick.md) | #55 |
  | `gauge` | **single-value** (one keyed row, one column — T16) | Phase 2 | [charts/gauge](charts/gauge.md) | #123 |
  | `pie` | category→value snapshot (rows-as-slices — T18) | Phase 2 | [charts/pie](charts/pie.md) | #124 |
  | `scatter` | cartesian (two value axes) | Phase 2 | (with its slice) | #125 |
  | `heatmap` | matrix (x cat × y cat → value) | Phase 2 | (with its slice) | #126 |

  Further types on demand (#122); an `echartsOptions` pass-through for exotic one-offs remains
  a later Phase-2 idea, subordinate to typed bindings (governance recorded on ADR-0007). A
  chart type the CLIENT bundle doesn't know renders an explicit **unsupported-chart-type
  placeholder** naming the type — never a silently-empty fallback chart (the legal N±1 skew
  case: new metadata, older bundle; ADR-0015). T-numbers are globally scoped to the charts
  area and stay stable across the per-type split (T1 lives in line-bar-area.md, T16 and the
  dial-label geometry T19–T20 in gauge.md, T17 in candlestick.md, T18 in pie.md — they remain
  test-traceability anchors).

### Streaming behavior

- T3. The chart subscribes to its bound table like any view; deltas land in a per-series ring
  buffer in the PanelStore, not in React state.
- T4. The per-window rAF scheduler flushes buffers once per frame using ECharts `appendData` /
  incremental `setOption` with `lazyUpdate: true`; animations are disabled on streaming series.
- T5. Append vs update semantics per series: *append* mode adds points keyed by timestamp
  (time-series); *update* mode replaces the point for an existing key (e.g. live bar chart of
  per-symbol values). Mode derives from the table key vs the series x-binding.
- T6. When a series buffer exceeds its point budget (derived from panel pixel width × a
  density factor, view-configurable `maxPoints`), the PanelStore downsamples with LTTB before
  handing data to ECharts; the raw retained history is bounded by `historyDepth`.
- T7. Conflated cadence applies as for grids (`updateCadenceMs`, default 100 ms); under overload
  the cadence degrades per D2 but the latest value is never dropped.
- T8. The panel status strip shows live/stale/gap identically to tables (driven by
  `TABLE_STATUS` and connection state).

### Metadata binding

- T9. Series→column binding is declared in view config: each series names `x` and `y` column
  refs (per-type bindings in the type docs — e.g. candlestick's OHLC quad, T17), display name,
  and style hints. Bindings are validated against the table schema at metadata publish time.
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
`legendPosition` (`"top" | "bottom"`, default `"bottom"` — T13/#117),
`xAxis.type` (`"time" | "value" | "category"` — T21) and `xAxis.range` (metadata 1.7, T22),
axis formats; per-type bindings live in their type docs (the gauge binding + its 1.3
position: [charts/gauge](charts/gauge.md) T16, and the shared top-level `titlePosition`
(`"top" | "bottom"`, default `"bottom"`, metadata 1.5) it is the first type to honor: T19;
the pie binding + its 1.4 position: [charts/pie](charts/pie.md) T18 — one home per rule).
Known chart types are pinned cross-language
by `metadata/vectors/charts` (#122); authoritative schema: doc 07. Contributed `settings` may expose e.g.
follow-mode default. Themes supply token sets consumed per T15.

## Out of scope

- Client-side technical-analysis computation (indicators are server-side virtual-table derives).
- Chart annotations/drawing tools; export-as-image (Phase 2 with CSV export).
- 3D/GL chart types.
