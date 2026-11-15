# Chart type: Histogram

**Phase:** first public release (#280). **Binding:** rows-as-samples over a row window
([../charts.md](../charts.md) T30). Part of the charts feature area (shared streaming, status, and
theming behavior apply; this type opts out of the cartesian bullets T5/T6/T9–T14 like pie); T-numbers
are globally scoped to the charts area.

## Functional behavior

- T29. **Histogram** draws the distribution of one numeric column across the bound table's CURRENT
  rows: the values are counted into equal-width bins and each bin is a bar.

  ```json
  { "chartType": "histogram",
    "histogram": { "column": "latencyMs", "bins": 20, "min": 0, "max": 500, "limit": 1000 } }
  ```

  - `column` (required): numeric (`int64`, `float64`, `decimal`; decimals arrive as numeric strings and
    convert with the row-window feeds' `finiteOf`, which, unlike `Number()`, reads an empty string as
    absent rather than 0). Checked against source tables and, through their compiled schema,
    virtual tables (T9, #272).
  - `bins` (optional): an integer 1..100, default 20.
  - `min` / `max` (optional, JSON numbers, **both or neither**, `min < max`, and `max − min` finite:
    `-1e308`/`1e308` are each finite but their difference is not): a FIXED range. Bin `i` covers
    `[min + i·w, min + (i+1)·w)` with `w = (max − min) / bins`; the last bin is closed, so a value equal to
    `max` counts in it. A value outside `[min, max]` is **not counted** (clamping it into an edge bin
    would make the edge bars lie) and is reported in the T30 note.
  - Without `min`/`max` the range is the **data's own extent**, recomputed on every change. That is the
    convenient default and the less stable one (the bins move as the extent moves), which is why a fixed
    range exists. When every value is equal, the range is `[v − 0.5, v + 0.5]` so there is one honest bar
    rather than a division by zero. When the extent's width is not finite (values near ±1.8e308), the
    chart shows the no-data state and the note counts every value as not counted, rather than dividing
    by infinity. An integer column binned over its own extent can get fractional bin widths and so a
    comb of empty bins; setting `bins` (or `min`/`max`) fixes it, and integer-aware binning is a
    follow-up (the client does not know a virtual table's column types at interpretation time).
  - `limit` (optional): the row window, an integer 1..1000, default 1000 (T30).
  - A row whose value is absent, null, or non-finite is not counted and is reported in the note. It is
    never counted as 0: a 0 bar from missing data is a value nobody measured. The note reads "*n*
    values not counted" (one value per row).
  - **Publish refuses** `xAxis`, `series`, `seriesKey`, `seriesCap`, `historyDepth`, `maxPoints` and
    `yAxes` on a histogram. Each would be accepted and ignored, which G2 (doc 16) forbids. It refuses
    unknown keys inside the `histogram` block for the same reason.
- **Rendering.** A whole-option builder (the gauge/pie seam, `registerChartOptionBuilder`), not the
  cartesian per-series registry: a `category` x axis of bin labels, a value y axis of counts, one `bar`
  series with `barCategoryGap: '0%'` (adjacent bins touch, so the chart reads as a distribution, not a
  set of categories), `animation: false`. Bin labels are the lower edge of each bin, formatted with
  `Intl.NumberFormat` in compact notation in the running locale, with enough significant digits that
  adjacent edges never format alike: the fewest significant digits, from 2 up, at which no two
  adjacent edges collide (compact notation at a fixed precision would label 1200 and 1240 both
  "1.2K"). The tooltip names the bin's interval (half-open, and closed
  for the last bin) and its count, through the `{b}` template (the bar's `name` has each `$` doubled,
  as the heatmap's does, #344; Intl numerals carry none today). The bin edges are computed by the
  feed, not by ECharts, so labels and counts come from one calculation; the feed hands the labels to the axis through the flush's
  option patch (components/frontend/charts.md), on every paint that carries the counts, and re-supplies
  both after a chart re-init (a theme switch resets `xAxis.data`: the pie's #123 lesson).
- **Degenerate states.** No counted value (an empty window, or every value not counted) renders the
  explicit centred no-data state, "awaiting data", never an empty axis pair that looks like a
  distribution of zeros. The option carries that text as a centred `graphic` element, hidden while
  there are counts and shown otherwise, toggled through the same option patch (a bar option has no
  `stillShowZeroSum`, the pie's mechanism).
- **Linking.** A link `filter`/`resubscribe` overlay is allowed, as for pie: it scopes the population.
- No legend, no zoom, no range control, no history.

## Mechanism and guards

Implementation design: [components/frontend/charts](../../components/frontend/charts.md) §Internal
design (row-window feeds, the option patch, `binHistogram`). The type and its block are new in
**metadataVersion 1.30**.

| Field | Server (publish) | Client (lenient, ADR-0015) |
|---|---|---|
| `chartType: "histogram"` below 1.30 | refused, *"requires metadataVersion 1.30+"* | the type is known, the binding is not honored: the no-data state (the pie's v14 precedent) |
| `histogram` block | required, an object | missing → the no-data state |
| `column` | required, a string, a numeric column (T9); source and virtual tables | missing/non-string → the binding is dropped |
| `bins` | integer 1..100 | clamped into 1..100 and truncated (pinned divergence) |
| `min`/`max` | JSON numbers, both or neither, `min < max`, finite width | used only when both are finite numbers with `min < max` and a finite width; otherwise the data extent (pinned divergence) |
| `limit` | integer 1..1000 | clamped and truncated |
| unknown `histogram` key | refused | ignored |
| `xAxis`, `series`, `seriesKey`, `seriesCap`, `historyDepth`, `maxPoints`, `yAxes`, `stack` | refused | ignored: the histogram is non-cartesian at mount (it joins gauge and pie), so no cartesian feed, `seriesKey` controller or range control is built |

Vector cases (`metadata/vectors/charts`): accept (source table, and a virtual table through
`virtualSchemas`); the 1.29 fence; missing block, missing column, unknown and non-numeric column;
`bins` 0, 101, 2.5; `min` without `max`; `min ≥ max`; a string `min`; an infinite width
(`-1e308`/`1e308`); `limit` out of bounds; an unknown block key; each refused cartesian key above.

## Consumers

The demo-system app (`e2e:system` suite) gets a histogram of resident memory per process over the
`processes` table (`rssBytes`, a fixed range 0..1 GiB in 32 bins). A process above 1 GiB is not
counted and shows in the note, so the running consumer exercises the note too. (`cpuPercent` would be
one dominant bar: most processes idle near 0.)
