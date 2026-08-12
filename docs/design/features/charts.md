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

- T1. MVP chart types: `line`, `bar`, `area`, `candlestick` (OHLC), each with multi-series
  support and a time or category x-axis.
- T2. Phase 2 grows the catalog **one type per tracked feature** (#122 umbrella): each type is
  its own binding design + validator rules + registry builder + tests, and the known-type list
  is pinned cross-language by the `metadata/vectors/charts` drift fixture. The catalog (plan
  state lives in the issues, per the repo convention):

  | type | binding | phase | issue |
  |---|---|---|---|
  | `line` / `bar` / `area` | cartesian (x-axis + series columns, T5 append/update) | MVP | — |
  | `candlestick` | cartesian + OHLC column quad (+ volume pane T9) | MVP | #55 |
  | `gauge` | **single-value** (one keyed row, one column — T16) | Phase 2 | #123 |
  | `pie` | category→value snapshot (rows-as-slices) | Phase 2 | #124 |
  | `scatter` | cartesian (two value axes) | Phase 2 | #125 |
  | `heatmap` | matrix (x cat × y cat → value) | Phase 2 | #126 |

  Further types on demand (#122); an `echartsOptions` pass-through for exotic one-offs remains
  a later Phase-2 idea, subordinate to typed bindings (governance recorded on ADR-0007). A
  chart type the CLIENT bundle doesn't know renders an explicit **unsupported-chart-type
  placeholder** naming the type — never a silently-empty fallback chart (the legal N±1 skew
  case: new metadata, older bundle; ADR-0015).
- T16. **Gauge** (#123, the first non-cartesian type — it defines the single-value binding):
  a `gauge` view renders ONE bound value as a dial. Binding
  `gauge: { keyValue, column, min?, max?, unit? }` — `keyValue` is the **key column's typed
  value as a string** (deliberately NOT named rowKey: a RecordKey string and a key column's
  value are distinct concepts in this framework), selecting the row whose single declared key
  column equals it. Publish validation: the bound table must declare **exactly one** `key`
  entry (keyless and composite-key tables rejected — the key→column derivation must be
  unambiguous) and, for source tables, that entry and `column` must be declared columns with
  `column` of a **numeric type** (the validator's column index widens from an id-set to
  id→type to check this — the first step of the deferred column-ref hardening; both checks are
  skipped for virtual tables, which have no static schema); `keyValue` non-empty;
  `xAxis`/`series` NOT required for this type; and `consumes[].reaction: "resubscribe"` is
  rejected on gauge views (a single-value dial has no scope for a link to re-point). `min < max` is validated (defaults 0/100); `unit` is a short
  display suffix on the dial label (a static axis annotation — deliberately not a doc-07
  `format` id, which format VALUES; one dial shows both). Current-value semantics: each delta
  replaces the dial value — no history, no append; values outside `[min,max]` pin the needle
  at the bound while the value label shows the actual reading. Before the first value arrives
  (or if the bound row never materializes — a data-plane fact no publish check can see) the
  dial renders an explicit **awaiting-value** state (no needle, em-dash label) — never a fake 0.
  A gauge has **no cartesian chrome** — no axes, zoom slider, or legend bands (the #112/#117
  strip layout does not apply); the dial + value label fill the panel.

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

- T9. Series→column binding is declared in view config: each series names `x` and `y` column refs
  (candlestick: `open/high/low/close`, optional `volume` sub-chart), display name, and style
  hints. Bindings are validated against the table schema at metadata publish time.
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
axis formats; for `gauge` (T16) the binding is `gauge: { keyValue, column, min?, max?, unit? }`
instead of `xAxis`/`series` — a validated field new in **metadataVersion 1.3** (the ADR-0023
precedent: added validated surface bumps the minor; a 1.3 validator also relaxes the
xAxis/series requirement for the gauge type only). Known chart types are pinned cross-language
by `metadata/vectors/charts` (#122); authoritative schema: doc 07. Contributed `settings` may expose e.g.
follow-mode default. Themes supply token sets consumed per T15.

## Out of scope

- Client-side technical-analysis computation (indicators are server-side virtual-table derives).
- Chart annotations/drawing tools; export-as-image (Phase 2 with CSV export).
- 3D/GL chart types.
