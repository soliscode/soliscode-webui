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

  So before each paint the flush aligns every stack group onto one shared x grid, from the members'
  RAW retained points, not from what they would render on their own (round 1 of the design review:
  aligning LTTB output gives a member its previous KEPT point where an exact retained sample existed,
  and aligning clipped output drops every member that has no sample at the window's left edge):
  - each member contributes its retained points inside the active range clip, **plus the last point at
    or before the clip's minimum** (the carry-in: the value the member held when the window opens),
    sorted by x (an `update`-mode member is a `Map` in insertion order, `series-buffer.ts`
    `renderData`, so sorting is not optional). With no active range, all retained points;
  - the grid is the sorted union of the members' x values inside the clip (a carry-in's own x is
    outside it and is not a grid point): shared outright when every member has the same x sequence,
    else a pairwise merge of the already-sorted members (§Cost);
  - each member's value at a grid x is its **as-of** value: its latest point at or before that x. That
    is the data plane's current-value semantics (a conflated row holds its value until the next
    update), so a member that did not sample at a grid x contributes what it held then, and never a
    value nobody measured. Before a member's first point (and with no carry-in) it is `null`, which
    ECharts leaves out of the stack (measured: with `[null, 20]` in the middle of three aligned
    members, the top member stacks to 100 + 1, not to NaN);
  - when the grid is longer than the group's render budget it is thinned evenly by position, always
    keeping the newest x, and the as-of values are read at the kept grid points. The budget is the
    largest of the members' own effective budgets (`SeriesBuffer`'s budget, which `setWindow` sets to
    2 × the panel width: after mount the `maxPoints` option no longer reaches it,
    `series-buffer.ts` `setWindow`, a separate defect filed as a follow-up);
  - all members of a group repaint together, even when only one changed, because every member's
    aligned array depends on every other member's x values.

  **Stacked members draw as steps.** As-of values are held values, so a stacked `line`/`area` member
  is drawn with ECharts' `step: 'end'`, the variant that holds a value until the next point (measured,
  echarts 6.1.0 SSR, points (0,0) (1,1) (2,2): `end` draws `M0 300 L150 300 L150 150 …`, flat at 0 until
  x=1 and then up; `start` rises first, `middle` halfway). Drawing held values with
  linear segments would show a slope between two grid points that no member had. The same series
  unstacked keeps its linear line: this is a deliberate difference, and the reason is that only the
  stacked drawing is built from held values. `bar` is unaffected.

  **An axis carrying a stack includes zero** (`scale: false`): an area fills down to the axis
  minimum, so a scaled axis whose minimum sits above zero would cut off the bottom band and the
  bands would stop showing their shares. An axis with no stack keeps `scale: true`.

  **Cost.** With k members of up to n retained points each (n ≤ `historyDepth`) and a budget B, a
  group's members on ONE sampling clock (every member has the same x sequence, the common case of a
  source that samples every row in one sweep) share their grid outright, O(k·n) to detect; otherwise
  the already-sorted members are merged pairwise, log₂ k linear passes, O(k·n·log k). The as-of read
  is O(k·n + k·B). It runs once per flush in which a member changed (the update cadence, 100 ms by
  default), not every frame. Measured by `stack-align.bench.ts` (`@soliscode/components`, `pnpm
  bench`) at 128 members × 600 points and B = 2400, on a machine at load average ~28 (other builds
  running), so the ratios mean more than the absolute times:

  | case | mean per flush | vs. the unstacked render of the same members |
  |---|---|---|
  | baseline: the existing unstacked render (one `[x, y]` per point) | 4.9 ms | 1× |
  | one sampling clock | 10.9 ms | ~2× |
  | a clock per member (worst case: a 76,800-point union) | 37 ms | ~8× |

  The worst case is dominated by its OUTPUT, not the merge: every member fills the group's whole
  grid, k·B = 307,200 points against the unstacked k·n = 76,800, and that is the data ECharts must
  stack and draw. A group that large on skewed clocks is the cost of asking for it; the design does
  not cap it, and a 128-band stacked chart is not one a reader can use. (The round-1 design named an
  absolute 4 ms budget; the measurement showed the existing unstacked path already takes 4.9 ms on
  this machine, so the bound is stated against that baseline instead.)

  The tooltip shows each member's own as-of value, not the running total: ECharts' default series
  tooltip reads `series.getRawValue(dataIndex)` (`lib/component/tooltip/seriesFormatTooltip.js` line
  55), and the stacked sum lives in a separate calculated dimension (`stackResultDimension`). An
  unstacked series on the same chart is not aligned and paints exactly as before.

  Publish refuses: a non-string or empty `stack`; `stack` on any chart type but `line`, `area`,
  `bar` (including `gauge` and `pie`, whose validators return early, so the check runs before those
  returns); two members of one group on different y axes (T27: a sum of values in different units);
  and `stack` below metadata 1.30 (*"requires metadataVersion 1.30+"*, the `titlePosition` 1.5 and
  `xAxis.range` 1.7 precedent for a new chart field; when the refusal landed no document below 1.30
  carried one, `git grep '"stack"'` over the bundled, example and vector documents, so it stops
  nothing from booting; the charts vectors now carry it at 1.29 on purpose, to pin the fence). The client honors `stack`
  only from 1.30 and ignores it below.
- T27. **A second y axis** (#280, metadata 1.30). A series may declare `yAxis: "left" | "right"`
  (default `left`), on `line`, `area`, `bar` and `scatter`. When any series is on the right, the chart
  draws a second value axis on the right (`scale: true`, or `false` when it carries a stack, T26) and
  no split lines of its own (two sets of grid lines over one plot area read as one misaligned set). The view config may name
  the axes: `yAxes: { "left": { "name": "Bytes" }, "right": { "name": "%" } }`; a name is drawn beside
  its axis. Publish refuses a `yAxis` value other than the two, a non-string `name`, an unknown key in
  `yAxes` or in either side's block, and a `yAxes.right` block when no series is on the right (a named
  axis that nothing draws on), `yAxis`/`yAxes` on `gauge`, `pie` and `histogram` (they have no
  value axis to put a series on), and both keys below 1.30 (the `stack` precedent above). With
  `seriesKey`, every instance of a template inherits its axis. The client honors them only from 1.30;
  an unknown `yAxis` value draws on the left (pinned divergence).

  The band stack (T13, #112, #117) is unchanged: `containLabel: true` already reserves label width on
  both sides, and the legend, axis labels and zoom slider keep their own strips. An axis name sits
  above its axis, inside the grid's top inset, which grows by one name band only when a name is
  declared: 22 px (measured, echarts 6.1.0 SSR, 12 px names: a name's centre sits 21 px above the grid
  top and its text reaches 27 px above, so 22 px puts it at 7..19 px under a bottom legend and at
  29..41 px under a top legend's 0..26 px band; 18 px would overlap the top legend by a pixel).

## Consumers

Stacking and the second axis: demo-system gets a stacked area of used memory by kind over the
`memory` table (`seriesKey: "id"`, its rows `physical` and `swap`, both bytes: used memory by kind, RAM
and swap, with the legend naming each), and a memory chart with used bytes on the left axis and used percent on the
right. The `memory` table is a single `aggregate` over `memory-history`, so `historySourceOf`
(`interpreter.ts`) gives it a history source and the stacked chart is backfilled (#136), so e2e runs
alignment over seeded points. It does not prove the carry-in: both rows are sampled on one sweep and
share x values, so the carry-in never changes their output. The proof is `alignStack`'s unit tests
(two members at different cadences under a clip, and an out-of-order update-mode member). Per-core CPU is not the consumer: the `cpu`
table carries the aggregate row `total` (`OshiSystemSampler.TOTAL_CORE`), which would stack on the
cores it already sums, and a `filter` stage to drop it would lose the backfill (`historySourceOf`
recognises only a lone `aggregate`). The 128-member scale is covered by the benchmark instead.

Everywhere — the Market watchlist price chart, demo-system's per-core CPU (line) and memory
(area) charts, and the dev-harness suites.
