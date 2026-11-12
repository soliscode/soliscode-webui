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
    misleading, which doc 16 G2 forbids): `seriesKey` and `seriesCap` (grouping points by a column is a
    follow-up, recorded on the issue); `historyDepth` and `maxPoints` (there is no history and nothing
    is downsampled); `xAxis.range` / `xAxis.ranges` (a trailing window anchored on the newest x has no
    meaning for a population of current rows); `series[].stack` (T26; stacking dots is meaningless);
    an unknown key in the `scatter` block. A second y axis (T27) is allowed.
- **Rendering.** An ECharts `scatter` series per declared series inside the cartesian scaffold (grid,
  axes, legend, `inside` + slider x zoom), `animation: false`, symbol size 6. The tooltip is
  `trigger: 'item'`, not the cartesian `axis` crosshair: an axis tooltip on a value x snaps to the
  nearest x and lists every series there, which for a scatter is an arbitrary set of unrelated dots.
  A point with an absent, null or non-finite coordinate is not drawn and is counted in the T30 note.
  The count is of POINTS (row × series), since one row can be drawn in one series and not in
  another; the note reads "*n* points not drawn".
- **Linking.** A link `filter`/`resubscribe` overlay is allowed, as for pie: it scopes the population.

## Mechanism and guards

Implementation design: [components/frontend/charts](../../components/frontend/charts.md) §Internal
design (row-window feeds). The type and its block are new in **metadataVersion 1.30**.

| Field | Server (publish) | Client (lenient, ADR-0015) |
|---|---|---|
| `chartType: "scatter"` below 1.30 | refused, *"requires metadataVersion 1.30+"* | the type is known (it renders), the `scatter` block is not honored: defaults apply (the pie's v14 precedent) |
| `xAxis.column` | required; numeric or timestamp (T9); source and virtual tables | missing → no points |
| `xAxis.type: "category"` | refused | drawn as declared; x still converts through `toNum`, so a numeric value plots at that category index and a non-numeric one not at all (T21) |
| `series[].column` | required, numeric | missing → that series draws nothing |
| `scatter.label` | optional; a declared column of any type but `bytes`; must be a string | non-string → no label |
| `scatter.limit` | integer 1..1000 | clamped into 1..1000 and truncated (pinned divergence, the pie precedent) |
| unknown `scatter` key | refused | ignored |
| `seriesKey`, `seriesCap`, `historyDepth`, `maxPoints` | refused | dropped by the interpreter (`historyDepth` left at its default), so no consumer sees them (components/frontend/charts.md §Client guards) |
| `xAxis.range`, `xAxis.ranges` | refused | dropped by the interpreter, and no range control is mounted (the gauge/pie exclusion in `chart-view` extends to scatter) |
| `series[].stack` | refused | ignored |
| `series[].yAxis`, `yAxes` | T27's rules | T27's rules |

Vector cases (`metadata/vectors/charts`): accept (source table, and a virtual table through
`virtualSchemas`); the 1.29 fence; missing x; unknown, string-typed and bytes-typed bindings (x, y,
label); a category x; `limit` 0, 1001 and 2.5; a non-string label; an unknown block key; each refused
cartesian key above; a right-axis series accepted.

## Consumers

The demo-system app (`e2e:system` suite) gets a scatter of the `processes` table, resident memory against CPU per
process, labelled by name, so the type has a running consumer and an e2e assertion.
