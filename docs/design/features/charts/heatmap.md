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
    distinct values are the axis CATEGORIES. A `timestamp` category is ordered by time and labelled as
    a local time of day (`Intl.DateTimeFormat`, hours to seconds) while the axis's categories fall on
    one local day, and with the date as well once they span more than one (daily columns would
    otherwise all read 00:00:00). How a category orders and merges follows the column's TYPE, as the
    server's typed sort does: a number (`int64`, `float64`, a timestamp) orders numerically; a `decimal`
    (it arrives as a numeric string) orders numerically and merges by EXACT value — a canonical decimal
    form, so `1.0`, `1.00` and `1e0` are one category (labelled by the first spelling seen) while `0.1`
    and `0.10000000000000000001`, equal as doubles, stay two; a decimal ORDERS exactly too, over the whole
    `BigDecimal` range, never through a double (`1e400` and `10e399` are one category, `-1e400` sorts
    first, `1e-400` sits between `0` and `0.1`); every other type
    (`string`, `enum`, `bool`) keeps its string identity and orders with `Intl.Collator` `numeric: true`,
    so on a string column `"007"` and `"7"`, or two digit-only ids beyond 2^53, stay distinct. An empty
    string labels as `(blank)` (the pie's rule) but keeps its own identity, apart from a literal
    `"(blank)"`. A NaN or infinite number is no category: that row is
    not drawn. Nor is an `int64` or `timestamp` category outside the safe-integer range (|v| ≥ 2^53): the worker decodes both carriers
    through `Number()` (`decodeFieldValue`), so `9007199254740992` and `9007199254740993` arrive as one
    double and could not be told apart — drawing one would silently merge two cells, while not drawing
    it says so in the note. (A `float64` is exact as itself, so a large double stays a category. A
    timestamp reaches 2^53 micros only in the 23rd century.)
  - `value` (required): numeric (`int64`, `float64`, `decimal`, converted with the row-window feeds'
    `finiteOf`, so an empty decimal string is absent, never 0). The raw value the tooltip shows is that
    `finiteOf` number, never the decoded field.
  - `min` / `max` (optional, JSON numbers, **both or neither**, `min < max`, finite width — the
    histogram's rule and its validator): a FIXED colour scale. Without them the scale is the data's own
    extent, recomputed on every change. All values equal → `[v − p, v + p]` with `p = max(0.5, |v|·4ε)`,
    one honest colour rather than a zero-width scale (a bare ±0.5 rounds away beyond 2^52); at
    ±`Number.MAX_VALUE`, where one side would overflow, the other side takes `2p` instead. An extent
    too wide to subtract (values near ±1.8e308) halves the scale and every cell's colour value together:
    the order of the colours is kept and the width becomes finite, where the histogram, which must
    divide the width into bins, shows no data instead.
  - `limit` (optional): the row window, an integer 1..1000, default 1000 (T30).
- **Cell identity is the (x, y) pair, not the row key.** A matrix has one cell per pair; two rows that
  land on one pair cannot both be drawn. The FIRST DRAWABLE row in window order is drawn and every
  later one is not drawn and counted in the note (below); a row that is itself not drawn (no
  coordinate, no finite value) claims no cell, so a valid row after it on the same pair is drawn. Neither summing (wrong for a percentage) nor averaging (wrong
  for a count) is right for every column, so the client does not choose: an app whose rows are not one
  per pair aggregates first, with a `groupBy [x, y]` virtual table (the pie's precedent, pie.md T18).
- **The window is sorted by `x` DESCENDING** (`sort: [{x, desc}]`, ties by record key, view-engine.md
  §Order). A population larger than `limit` must lose rows somewhere, and the order decides where:
  - in x order the rows a window drops are WHOLE x columns at the low end of the SERVER's order, plus at
    most one partial column at the boundary (`RowComparator`: DESC negates the column only, nulls last,
    ties by record key ascending). For a numeric, `decimal` or timestamp x that order is the rendered
    one (`FieldValues.compare`: numbers through `BigDecimal`), so the dropped columns are a contiguous
    band at the left of the matrix. For a text x (`string`, `enum`) the server orders by code point
    (`String.compareTo`) while the axis renders with `Intl.Collator` `numeric: true`, so the kept
    columns are contiguous in code-point order but need not be in the rendered order (`2, 11, 19, 100`
    at limit 2 keeps `2` and `19`). That is accepted rather than aligned: a numeric collator is what
    makes `cpu2` read before `cpu10`, and a text x large enough to be truncated says so in the note.
    The guarantee is stated for ordered x types only; Record-key order (scatter and histogram, T30) drops
    whatever the key order puts last: for the demo's `<core>@<sampleTime>` key that is whole CORES (y
    rows), and for a general key cells scattered through the matrix — either reads as missing data;
  - for the case that drives this type, a time x, descending keeps the NEWEST columns, which is the
    part of a live matrix worth showing.
  The boundary column can be partial (the window ends partway through one x value's rows); its missing
  cells are blank, as any absent cell is, and the "*shown* of *total* rows" note says a subset is drawn.
  For the demo it is permanently partial whenever `limit` is not a multiple of the core count plus one,
  and missing the cells whose keys sort last (`total@…` after `cpuN@…`).
  **Wire cost.** A descending window over a growing table shifts every row's rank on each insertion:
  each sweep of the demo inserts *cores + 1* rows at rank 0 of a 1000-row window, and `WindowDiffer`
  emits a Move for every shifted row (netted per key by the conflation scheduler), so about 1000 Moves
  per sweep per open heatmap — some 30 KB/s at 1 Hz with ~25-byte keys. Bounded by `limit` and the
  cadence, and not prohibitive; an ascending window cannot replace it (it would keep the OLDEST rows).
  A binding the client dropped (no `x` to sort by) subscribes the histogram's default: an unsorted
  1000-row window, drawing the no-data state.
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
  a continuous `visualMap` on the right edge, labelled with its high and low values (a colour key is
  part of reading a heatmap: without one, or with a bare gradient, colours have no values), `animation: false`. The colour ramp is the theme's (T15): the first series
  colour, with its alpha rising from 0.15 at the low end to opaque at the high end (`visualMap`
  `inRange.colorAlpha`), re-derived on a theme switch. A low cell is faint but tinted, so a measured 0%
  stays distinct from an absent (blank) cell. The tooltip is
  `trigger: 'item'`: "*x* · *y*: *value*", the RAW value unformatted (the pie's rule: no format
  vocabulary is implemented in the client). The labels are data, so the line is precomputed into the
  cell's `name` and shown through a function formatter that HTML-encodes it (`tooltipText`, the
  five characters ECharts' own `encodeHTML` encodes), since `TooltipView` inserts a function
  formatter's return value as raw HTML. A string template is not used: ECharts' `formatTpl`
  substitutes each placeholder with `String.replace`, in turn, so a `$&` or a later placeholder
  (`{c0}`) in a label would be read as template syntax, and the template has no escape (#344, #349).
  The pie and histogram tooltips share the encoder through a second formatter, which encodes
  "*name*: *value*". Both formatters take `trigger: 'item'` params, a single datum; the array form
  (an axis trigger, never produced here) renders its first element.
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
  into a bucket. That is #342 (a follow-up), not designed here.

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

Which categories are timestamps, decimals or `int64` is read from the **SUBSCRIBED schema**, not the interpreter:
the client does not know a virtual table's column types at interpretation time (histogram.md), and the
decoded value cannot say (a `decimal` and a `string` both arrive as strings). The kinds ride the binding, are re-derived on a readopt from the retained schema (the #111 `microsToMillis` path in
`chart-view`), and a change re-renders the chart, which rebuilds its feeds in a passive effect. As for
#111, nothing orders that effect before the first delta's paint, so a timestamp axis can show raw micros
(order or merge a decimal axis as text, or merge two int64 categories beyond the safe range) for a
transient paint at mount; every later paint is right.

Vector cases (`metadata/vectors/charts`), each with its client expectation (the binding absent, the
`limit` clamp, the data-extent fallback for a bad `min`/`max`): accept (source table; a virtual table
through `virtualSchemas`; one without schemas, SOURCE_ONLY, not checked); a virtual-table refusal
against the compiled schema (a string `value`); the 1.30 fence; missing block, missing or empty
`x`/`y`/`value`; unknown, bytes-typed and non-string bindings; a string or timestamp `value` refused;
`int64`/`decimal` values and string/enum/bool/numeric categories accepted; a timestamp `x` and `y`
accepted; the `min`/`max` rules; `limit` 0, 1001, 2.5 and beyond a long; an unknown block key; a
non-object block; each refused cartesian key above. A `heatmap` block on any other chart type is
refused (charts.md, #343).

## Consumers

The demo-system app (`e2e:system` suite) gets **CPU Heatmap** (`panel.cpu-heatmap`, from Add panel):
per-core CPU% over the newest sweeps of `cpu-history`, `x: sampleTime`, `y: core`, `value: percent`, a
fixed 0..100 scale. The window covers `1000 / (cores + 1)` sweeps at 1 Hz, so it depends on the host:
about 90 s with 10 cores, 15 s with 64, and the "1,000 of *n* rows" note appears once the retained
history (600 s) outgrows the window, which a 2-core host reaches only after about 333 s. The e2e
therefore asserts only what holds on any host: the panel paints, the y categories include `total` and
at least one core, cells are drawn, and the colour key is present. The note's mechanics are covered by
the `chart-view` and `createRowNoteReporter` unit tests, not the e2e.
