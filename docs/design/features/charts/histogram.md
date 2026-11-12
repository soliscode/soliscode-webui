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
    convert with the shared `toNum`). Checked against source tables and, through their compiled schema,
    virtual tables (T9, #272).
  - `bins` (optional): an integer 1..100, default 20.
  - `min` / `max` (optional, JSON numbers, **both or neither**, `min < max`): a FIXED range. Bin `i` covers
    `[min + i·w, min + (i+1)·w)` with `w = (max − min) / bins`; the last bin is closed, so a value equal to
    `max` counts in it. A value outside `[min, max]` is **not counted** (clamping it into an edge bin
    would make the edge bars lie) and is reported in the T30 note as excluded.
  - Without `min`/`max` the range is the **data's own extent**, recomputed on every change. That is the
    convenient default and the less stable one (the bins move as the extent moves), which is why a fixed
    range exists. When every value is equal, the range is `[v − 0.5, v + 0.5]` so there is one honest bar
    rather than a division by zero.
  - `limit` (optional): the row window, an integer 1..1000, default 1000 (T30).
  - A row whose value is absent, null, or non-finite is not counted and is reported as excluded. It is
    never counted as 0: a 0 bar from missing data is a value nobody measured.
  - **Publish refuses** `xAxis`, `series`, `seriesKey`, `stack` and `yAxis` on a histogram. Each would be
    accepted and ignored, which G2 (doc 16) forbids. It refuses unknown keys inside the `histogram` block
    for the same reason.
- **Rendering.** A whole-option builder (the gauge/pie seam, `registerChartOptionBuilder`), not the
  cartesian per-series registry: a `category` x axis of bin labels, a value y axis of counts, one `bar`
  series with `barCategoryGap: '0%'` (adjacent bins touch, so the chart reads as a distribution, not a
  set of categories), `animation: false`. Bin labels are the lower edge of each bin, formatted by the
  `Intl.NumberFormat` compact notation of the running locale; the tooltip names the half-open interval
  and the count. The bin edges are recomputed by the feed, not by ECharts, so both labels and counts
  come from one calculation.
- **Degenerate states.** No counted value (an empty window, or every value excluded) renders the
  explicit centred no-data state, "awaiting data", never an empty axis pair that looks like a
  distribution of zeros.
- **Linking.** A link `filter`/`resubscribe` overlay is allowed, as for pie: it scopes the population.
- No legend, no zoom, no range control, no history.

## Consumers

The demo-system app (`e2e:system` suite) gets a histogram of CPU per process over the `processes` table, so the
type has a running consumer and an e2e assertion.
