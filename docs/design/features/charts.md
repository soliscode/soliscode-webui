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
allocated HERE (globally scoped anchors; allocated: T1–T20, next free: T21):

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
