# Chart type: Heatmap

**Phase:** Phase 2 (#126, the last type on the #122 roadmap). **Binding:** matrix (rows-as-cells over a
sorted row window, [../charts.md](../charts.md) T30). Part of the charts feature area (shared streaming,
status, and theming behavior apply; this type opts out of the cartesian bullets T5/T6/T9–T14 like pie
and histogram); T-numbers are globally scoped to the charts area.

## Functional behavior

- T31. **Heatmap** draws the bound table's CURRENT rows as a matrix: each row is one CELL at
  (`x` category, `y` category), coloured by its numeric `value` on a continuous scale.

  ```json
  { "chartType": "heatmap",
    "heatmap": { "x": "sampleTime", "y": "core", "value": "percent",
                 "min": 0, "max": 100, "limit": 1000 } }
  ```

  - `x`, `y` (required): columns of any type but `bytes` (the `seriesKey` / scatter-label rule). Their
    distinct values are the axis CATEGORIES. A `timestamp` category is labelled as a local time of day
    (`Intl.DateTimeFormat`, hours to seconds) and ordered by time; any other value is stringified, and an
    empty string labels as `(blank)` (the pie's rule).
  - `value` (required): numeric (`int64`, `float64`, `decimal`, converted with the row-window feeds'
    `finiteOf`, so an empty decimal string is absent, never 0).
  - `min` / `max` (optional, JSON numbers, **both or neither**, `min < max`, finite width — the
    histogram's rule and its validator): a FIXED colour scale. Without them the scale is the data's own
    extent, recomputed on every change (all values equal → `[v − 0.5, v + 0.5]`, one honest colour rather
    than a division by zero).
  - `limit` (optional): the row window, an integer 1..1000, default 1000 (T30).
- **Cell identity is the (x, y) pair, not the row key.** A matrix has one cell per pair; two rows that
  land on one pair cannot both be drawn. The FIRST in window order is drawn and every later one is not
  drawn and counted in the note (below). Neither summing (wrong for a percentage) nor averaging (wrong
  for a count) is right for every column, so the client does not choose: an app whose rows are not one
  per pair aggregates first, with a `groupBy [x, y]` virtual table (the pie's precedent, pie.md T18).
- **The window is sorted by `x` DESCENDING** (`sort: [{x, desc}]`, ties by record key, view-engine.md
  §Order). A population larger than `limit` must lose rows somewhere, and the order decides where:
  - in x order the rows a window drops are WHOLE x columns at the low end, plus at most one partial
    column at the boundary — a contiguous band of the matrix. Record-key order (scatter and histogram,
    T30) would drop cells scattered across the whole matrix, which reads as missing data everywhere;
  - for the case that drives this type, a time x, descending keeps the NEWEST columns, which is the
    part of a live matrix worth showing.
  The boundary column can be partial (the window ends partway through one x value's rows); its missing
  cells are blank, as any absent cell is, and the "*shown* of *total* rows" note says a subset is drawn.
- **Axes.** Categories are ordered ascending: numbers (and timestamps) numerically, anything else with
  `Intl.Collator` `numeric: true` (so `cpu2` sorts before `cpu10`), numbers before strings. x reads left
  to right; y reads top to bottom (`yAxis.inverse`), so the first category is the top row. The cells
  reference categories by INDEX, so two categories whose labels format alike (two timestamps within one
  second) stay two columns.
- **What is not drawn**, counted in the T30 note as "*n* rows not drawn": a row whose `x` or `y` is
  absent or null; a row whose value is absent, null, or non-finite (never drawn as 0: a 0 cell from
  missing data is a value nobody measured); a row whose cell is already taken. A value OUTSIDE a fixed
  `[min, max]` IS drawn, in the scale's edge colour, and its tooltip shows the raw value: unlike a
  histogram bar (T29), a heatmap cell stays at its true position, so saturating its colour hides
  nothing, while dropping it would blank a real measurement (a core at 100.4%).
- **Rendering.** A whole-option builder (the gauge/pie/histogram seam, `registerChartOptionBuilder`): two
  `category` axes whose labels the feed supplies through the flush's option patch, one `heatmap` series,
  a continuous `visualMap` on the right edge (a colour key is part of reading a heatmap: without one,
  colours have no values), `animation: false`. The colour ramp is the theme's (T15): from the chart's
  grid-line colour (low) to the first series colour (high), re-derived on a theme switch. The tooltip is
  `trigger: 'item'`: "*x* · *y*: *value*", the RAW value unformatted (the pie's rule: no format
  vocabulary is implemented in the client). The labels are data, so the tooltip HTML-escapes them
  (ECharts renders a function formatter's string as HTML).
- **Degenerate states.** No drawn cell (an empty window, or every row not drawn) renders the explicit
  centred no-data state, "awaiting data" — the histogram's `graphic` text, toggled through the same
  option patch — never an empty pair of axes that looks like a matrix of nothing.
- **Linking.** A link `filter`/`resubscribe` overlay is allowed, as for pie: it scopes the population.
- No legend, no zoom, no range control, no history. The axis labels and the colour key re-supply on
  every paint and after a chart re-init (the histogram's lesson: a theme switch resets axis `data`).

### Where the time matrix comes from (the #126 question)

The issue asked whether a time-bucketed matrix (per-core CPU over time) is client-accumulated, like the
cartesian series buffers, or a virtual-table concern. It is **neither for the consumer, and a
virtual-table concern in general**:

- The heatmap reads current rows (T30), like the other row-window types. It keeps no history of its own:
  a client-accumulated matrix would be a second, unbounded copy of what a table already holds, would be
  lost on every reload and gap re-snapshot, and would differ between two panels opened at different
  times. Accumulating a series in the client is justified for a line chart (T3–T6, a ring buffer over
  one row's updates); a matrix of rows is what tables are.
- A table that already holds one row per (time, category) is already the matrix. The system plugin's
  `cpu-history` is exactly that: one row per core per sweep, every core of a sweep stamped with the
  same `sampleTime` (`SystemInfoPlugin`), retained for `historyWindowMs`. So the demo heatmap binds it
  directly, `x: sampleTime`, `y: core`, and the x-descending window keeps the newest sweeps.
- Coarser buckets (one column per minute, say) are an `aggregate` with a bucketed `groupBy` — a
  virtual-table concern. The view engine cannot express it today: a `timestamp` column is not a CEL
  variable (`CelExpression`: timestamp, bytes and enum stay undeclared), so a `derive` cannot floor one
  into a bucket. That is recorded as a follow-up issue, not designed here.

## Mechanism and guards

Implementation design: [components/frontend/charts](../../components/frontend/charts.md) §Internal
design (row-window feeds, the option patch, `buildHeatmapMatrix`). The type and its block are new in
**metadataVersion 1.31**.

| Field | Server (publish) | Client (lenient, ADR-0015) |
|---|---|---|
| `chartType: "heatmap"` below 1.31 | refused, *"requires metadataVersion 1.31+"* | the type is known, the binding is not honored: the no-data state (the pie's v14 precedent) |
| `heatmap` block | required, an object | missing → the no-data state |
| `x`, `y` | required, strings; a declared column of any type but `bytes`; source and virtual tables | missing/non-string → the binding is dropped |
| `value` | required, a string, a numeric column (T9); source and virtual tables | missing/non-string → the binding is dropped |
| `min`/`max` | the histogram's rule: numbers, both or neither, `min < max`, finite width | used only when usable; otherwise the data extent (pinned divergence) |
| `limit` | integer 1..1000 | clamped and truncated |
| unknown `heatmap` key | refused | ignored |
| `xAxis`, `series`, `seriesKey`, `seriesCap`, `historyDepth`, `maxPoints`, `yAxes`, `stack` | refused | ignored: the heatmap is non-cartesian at mount (it joins gauge, pie and histogram), so no cartesian feed, `seriesKey` controller or range control is built |

Which categories are timestamps is read from the **SUBSCRIBED schema**, not the interpreter: the client
does not know a virtual table's column types at interpretation time (histogram.md), and SUBSCRIBED
arrives before the first delta, so no row is ever labelled as raw micros. The flags ride the binding, are
re-derived on a readopt from the retained schema (the #111 `microsToMillis` path in `chart-view`), and a
change re-renders the chart.

Vector cases (`metadata/vectors/charts`): accept (source table, and a virtual table through
`virtualSchemas`); the 1.30 fence; missing block, missing `x`/`y`/`value`; unknown, bytes-typed and
non-string bindings; a non-numeric `value`; a timestamp `x` accepted; the `min`/`max` rules; `limit`
0, 1001, 2.5; an unknown block key; a non-object block; each refused cartesian key above.

## Consumers

The demo-system app (`e2e:system` suite) gets **CPU Heatmap** (`panel.cpu-heatmap`, from Add panel):
per-core CPU% over the newest sweeps of `cpu-history`, `x: sampleTime`, `y: core`, `value: percent`, a
fixed 0..100 scale. At 1 Hz with 10 cores plus `total` the 1000-row window is about 90 seconds, and the
note reads "1,000 of *n* rows" once the retained history exceeds the window — the running consumer
exercises the note too.
