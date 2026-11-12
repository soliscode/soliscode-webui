# Chart types: Line, Bar, Area

**Phase:** MVP. **Binding:** cartesian (the base case).
Part of the charts feature area ([../charts.md](../charts.md) — the shared behavior IS most of
these types' spec); T-numbers are globally scoped to the charts area.

## Functional behavior

- T1. MVP chart types: `line`, `bar`, `area`, and `candlestick` (OHLC, T17 — since #274 the finance
  pack's `finance.candlestick`, [../packs/finance-candlestick.md](../packs/finance-candlestick.md)), each with multi-series support and a time or
  category x-axis; `area` is `line` with a fill. Append vs update semantics follow the x
  binding ([../charts.md](../charts.md) T5); the `seriesKey` fan-out (T10),
  zoom/crosshair/legend interactions (T11–T13), and theming (T15) apply unchanged to the
  types this doc owns.

- T26. **Stacked series** (#280, metadata 1.30). A series may declare `stack: "<group>"` (a non-empty
  string). Series sharing a group on the same y axis are drawn stacked: each one's value is drawn on
  top of the sum of the group members before it, in declaration order (with `seriesKey`, every
  instance of a template inherits its group, in the order the fan-out discovers them). `area` fills
  between a member and the one below; `bar` stacks the bars. Negative values stack separately from
  positive ones (ECharts' default `samesign` strategy). A series hidden from the legend leaves the
  stack, and the members above it close the gap (measured, ECharts 6.1).

  **The framework lines the members up; ECharts does not.** Measured on echarts 6.1.0:
  ECharts stacks by x VALUE only on an ordinal (`category`) axis, and by array POSITION on `time` and
  `value` axes (`lib/data/helper/dataStackHelper.js` lines 90–126: `byIndex` is forced true unless the
  base dimension is ordinal). Series whose x values are not identical, element for element, therefore
  stack onto the wrong points, and the chart is confidently wrong: two series at
  `[1000, 2000, 3000]` and `[2000, 3000]` drew the second series' x=2000 point at 20 + 1 (the first
  series' x=1000 value), not 20 + 2. Real streams do not stay aligned: each `seriesKey` row samples on
  its own clock, conflation can drop one key's intermediate update but not another's, a ring
  evicts per buffer, and LTTB keeps different points from each series. A category x, the only kind
  ECharts aligns, is not plottable (T21).

  So before each paint the flush aligns every stack group onto one shared x grid:
  - the grid is the sorted union of the members' rendered x values (after the range clip and
    downsampling each member already had); when it is longer than the render budget (2 × the panel
    width in px, the `SeriesBuffer` budget, or `maxPoints` when set) it is thinned evenly by
    position to the budget, always keeping the newest x;
  - each member's value at a grid x is its **as-of** value: its latest point at or before that x.
    That is the current-value semantics the data plane already has (a conflated row holds its value
    until the next update), so a member that did not sample at a grid x still contributes what it
    held then. Before a member's first point it is `null`, which ECharts leaves out of the stack
    (measured: with `[null, 20]` in the middle of three aligned members, the top member stacks to
    100 + 1, not to NaN);
  - all members of a group repaint together, even when only one changed, because every member's
    aligned array depends on every other member's x values.

  The tooltip shows each member's own as-of value, not the running total: ECharts' default series
  tooltip reads `series.getRawValue(dataIndex)` (`lib/component/tooltip/seriesFormatTooltip.js` line
  55), and the stacked sum lives in a separate calculated dimension (`stackResultDimension`). An unstacked series on the same chart is not aligned and
  paints exactly as before.

  Publish refuses: a non-string or empty `stack`; `stack` on any chart type but `line`, `area`,
  `bar`; two members of one group on different y axes (T27: a sum of values in different units).
- T27. **A second y axis** (#280, metadata 1.30). A series may declare `yAxis: "left" | "right"`
  (default `left`), on `line`, `area`, `bar` and `scatter`. When any series is on the right, the chart
  draws a second value axis on the right with `scale: true` like the left one and no split lines of its
  own (two sets of grid lines over one plot area read as one misaligned set). The view config may name
  the axes: `yAxes: { "left": { "name": "Bytes" }, "right": { "name": "%" } }`; a name is drawn beside
  its axis. Publish refuses a `yAxis` value other than the two, a non-string `name`, an unknown key in
  `yAxes` or in either side's block, and a `yAxes.right` block when no series is on the right (a named
  axis that nothing draws on). With `seriesKey`, every instance of a template inherits its axis.

  The band stack (T13, #112, #117) is unchanged: `containLabel: true` already reserves label width on
  both sides, and the legend, axis labels and zoom slider keep their own strips. An axis name sits
  above its axis, inside the grid's top inset, which grows by one name band only when a name is
  declared; the band's height is measured at implementation (the #112 method) and recorded here.

## Consumers

Stacking and the second axis: demo-system gets a stacked per-core CPU area (the `cpu` table fanned out
by `core`) and a memory chart with used bytes on the left axis and used percent on the right.

Everywhere — the Market watchlist price chart, demo-system's per-core CPU (line) and memory
(area) charts, and the dev-harness suites.
