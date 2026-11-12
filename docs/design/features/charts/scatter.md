# Chart type: Scatter

**Phase:** first public release (#280; supersedes the #125 slice). **Binding:** rows-as-points over a
row window ([../charts.md](../charts.md) T30). Part of the charts feature area; T-numbers are globally
scoped to the charts area.

## Functional behavior

- T28. **Scatter** plots the bound table's CURRENT rows as points: each subscribed row is one point per
  declared series, at `(xAxis.column, series[].column)`. It answers "how do these two measures relate
  across rows" (risk against return per instrument, latency against size per order), which a line
  chart cannot: a line chart draws ONE row over time (the static path windows a single row,
  `chart-view.tsx` `buildChartSubscribeSpec`), or one row per key over time (`seriesKey`).

  The config is the cartesian one plus an optional block:

  ```json
  { "chartType": "scatter",
    "xAxis": { "column": "risk", "type": "value" },
    "series": [ { "id": "ret", "name": "Return", "column": "return1d", "yAxis": "left" } ],
    "scatter": { "label": "symbol", "limit": 500 } }
  ```

  - **Point identity is the row key**, as for a pie slice (pie.md T18). Two rows with the same x are two
    points. That is why scatter does not reuse the line chart's buffers: the static path binds
    `update`-mode `SeriesBuffer`s keyed BY x (`chart-stream.ts` `createSeriesFeeds`; `series-buffer.ts`
    `keyed: Map<x, y>`), so a second row at the same x would overwrite the first, a dot silently lost.
  - **Current-value semantics.** A point moves when its row updates and disappears when its row leaves
    the window. There is no history, so `historyDepth`, `maxPoints`, and the history backfill (#136) do
    not apply, and nothing is downsampled: the row window bounds the points.
  - `scatter.label` (optional) names the column whose value labels a point in the tooltip (stringified;
    any type but `bytes`, the `seriesKey` rule). Without it the tooltip shows the series name and the
    coordinates.
  - `scatter.limit` (optional) is the row window, an integer 1..1000, default 1000 (T30).
  - **The x axis** may be `value` or `time`. A `category` x is refused at publish: it is not plottable
    (charts.md T21, `toNum` coerces every x). The x and y column types are T9's: x numeric or a
    timestamp, y numeric. A `timestamp` x converts micros to millis exactly as the line path does
    (`microsToMillis`, #111).
  - **What scatter refuses at publish** (each would be accepted and do nothing, or do something
    misleading): `seriesKey` (grouping points by a column is a follow-up, recorded on the issue);
    `xAxis.range` / `xAxis.ranges` (a trailing window anchored on the newest x has no meaning for a
    population of current rows); `series[].stack` (T26; stacking dots is meaningless). A second y axis
    (T27) is allowed.
- **Rendering.** An ECharts `scatter` series per declared series inside the cartesian scaffold (grid,
  axes, legend, `inside` + slider x zoom), `animation: false`, symbol size 6. The tooltip is
  `trigger: 'item'`, not the cartesian `axis` crosshair: an axis tooltip on a value x snaps to the
  nearest x and lists every series there, which for a scatter is an arbitrary set of unrelated dots.
  Non-finite coordinates are skipped and counted in the T30 note.
- **Linking.** A link `filter`/`resubscribe` overlay is allowed, as for pie: it scopes the population.

## Consumers

The demo-system app (`e2e:system` suite) gets a scatter of the `processes` table, resident memory against CPU per
process, labelled by name, so the type has a running consumer and an e2e assertion.
