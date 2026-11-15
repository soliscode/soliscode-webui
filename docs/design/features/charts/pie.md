# Chart type: Pie

**Phase:** Phase 2 (#124). **Binding:** category→value snapshot (rows-as-slices).
Part of the charts feature area ([../charts.md](../charts.md) — shared streaming, status, and
theming behavior apply; this type opts out of the cartesian bullets T5/T6/T9–T14 like gauge);
T-numbers are globally scoped to the charts area.

## Functional behavior

- T18. **Pie** (#124, the second non-cartesian type — it defines the category→value snapshot
  binding): a `pie` view renders the bound table's rows as slices. Binding
  `pie: { category, value, limit? }` — each subscribed ROW is one slice. **Slice identity is
  the row's record key**; the `category` column's value is the slice's LABEL only (any column
  type, stringified; an empty/absent category labels as `(blank)`). Duplicate labels are legal
  and render as distinct slices — each slice carries an explicit FEED-assigned color
  (ECharts' name-memoized palette would give same-named slices one color and reshuffle on
  every re-rank): each row key holds a ramp POSITION, assigned first-seen as the lowest
  position no live key holds; a departed key frees its position for entrants
  (prune-then-assign — the map stays bounded by the window), so slices visible together are
  guaranteed distinct colors whenever the window fits the ramp. Accepted consequences: a
  slice leaving and re-entering may return in a new color, and with `limit` above the ramp
  size duplicates wrap deterministically. A chart re-init (theme switch) re-colors held
  positions in place from the fresh theme's ramp — a slice keeps its ramp position across
  themes.
  An app that wants one slice per label aggregates first (a `groupBy` virtual table — the
  demo consumer below does exactly this).
- **Top-N membership is the subscription itself**: the view subscribes server-sorted by
  `value` descending with a window of `limit` rows (`limit` plays the `seriesCap` role —
  the subscription row window; default 10, publish-validated 1..50), so slice membership
  follows the live ranking. There is NO synthetic "other" bucket (the remainder is unknown to
  the client by construction). **Percentage readouts are forbidden by default**: an ECharts
  `{d}` percent is computed over the shown top-N and would read as "% of the whole" — the
  false whole the no-bucket decision avoids. The label shows the category string; the tooltip
  shows label + the RAW value (both through function formatters: the tooltip's HTML-encodes its
  text with the heatmap's `tooltipText`; the label returns the name as is, since it is canvas text,
  not HTML, and sets no `rich` styles to parse `{style|…}` tokens; a string template would read
  `$`, `{c0}` or `{@…}` in a category as template syntax, #344/#349) — deliberately
  unformatted: no format-id vocabulary is implemented in the client today (declared `format`
  fields are carried but unconsumed everywhere), so this slice specs only what renders; human
  units (bytes etc.) are the format-catalog follow-up recorded on demo-system slice 4.
- **Degenerate states**: `stillShowZeroSum: false` — an empty window, or one with no POSITIVE
  value (all zero, non-finite, or negative — a negative slice angle is meaningless), renders an
  explicit centered **no-data** state ("awaiting data"), never
  ECharts' default equal-slice pie (a confident chart asserting ten identical values from no
  data). An individual zero slice is kept at zero angle (its label line stays legible); a
  non-finite value renders that slice at 0. A non-finite value in the value column is **ordered, not fatal**: it
  is a server-side sort key here, and it used to THROW on the ingest path (the defect #128 tracked,
  closed by #135), which is why this slice originally demanded finiteness at the source. That
  blanket contract is retired, and what replaces it is narrower: a `NaN` ranks beside `null`
  (view-engine.md §Order), so it sinks to the bottom of this view's `value desc` window and cannot
  displace real slices — but **`+Infinity` legitimately ranks first**, because it is the largest
  value, and would occupy a top-N slot while rendering at zero angle. Sources feeding a ranked
  window should not emit infinities; a NaN is now harmless. A missing value sorts last under
  `desc` — effectively out of the window.
- Publish validation: `category` and `value` required; for source tables both must be declared
  columns with `value` numeric (virtual tables too, against their compiled schema since #272); `limit` an
  integer in 1..50 when present; `xAxis`/`series` NOT required, and from metadata 1.30 refused, with
  the history keys `seriesKey`/`seriesCap`/`historyDepth`/`maxPoints` (doc 16 G2, #348; below 1.30 they
  stay accepted and ignored); `legendPosition` validated for
  shape but ignored at render (gauge parity). Unlike gauge, link overlay consumes
  (`filter`/`resubscribe`) are **allowed**: the pie's own subscription uses SORT + window,
  never the filter — a linked filter overlay legitimately scopes the slice population. A pie
  has **no cartesian chrome** (no axes, zoom, or legend bands).

## Mechanism and guards

Implementation design: [components/frontend/charts](../../components/frontend/charts.md)
§Internal design — the `registerChartOptionBuilder` seam (a self-contained `pie` option), a
`PieFeed` reading the windowed rows into keyed `{name, value, itemStyle}` slice data on the
shared FlushScheduler/visibility path, and the sort-carrying subscribe spec, whose sort joins
the readopt identity **by value** (a serialized sort key beside the serialized filter — a
reference compare of two fresh arrays would needs-reload every readopt). Metadata schema:
[doc 07](../../system/07-metadata-schema.md). The binding is a validated field new in
**metadataVersion 1.4** (the ADR-0023 precedent; the 1.4 validator also relaxes the
`xAxis`/`series` requirement for this type, and the client honors the binding only from 1.4 —
the pins precedent). Cross-language accept/reject parity: `metadata/vectors/charts` — the
slice RE-POINTS the existing unsupported-type case to a synthetic `not-a-chart` (it currently
uses `pie`, which inverts on both sides the moment pie ships; #125/#126 note: never pin that
case on a roadmap type) and adds the pie cases (accept; the 1.3 version fence; missing/blank
category or value; non-numeric value; limit out of bounds / non-integer; virtual-table skip).

## Consumers

demo-system slice 3 ([modules/demo-system-app](../../modules/demo-system-app.md)): the
**Memory by Process** panel — a pie over a `groupBy` **aggregate virtual table**
(`sum(rssBytes) group by name`, re-keyed by `name` so labels are honest and unique; the raw
`processes` table would show several `chrome` slices for one application), `limit: 10`.
Metadata-only — no server changes.
