# Panel pack type: `finance.depth-chart`

**Phase:** first public release (#296, ADR-0045 D9). **Pack:** `finance` (`client/packs/finance`,
installed into `webui.packs.dir` like any pack, ADR-0046). The second of the finance pack's book
panels, after [`finance.order-book`](finance-order-book.md) (#295), and reading the same `book` table
(#294) or any table of the same shape.

## What it shows

The standard market-depth chart for ONE instrument: the cumulative bid size and the cumulative ask
size against price, as two stepped, filled areas that meet the price axis at the spread. Bids are on
the left, rising toward lower prices (the size resting at or above each price); asks are on the right,
rising toward higher prices (the size resting at or below each price). An optional dashed vertical
line marks the mid price. Hovering shows the price and the cumulative size under the pointer. It is a
read-only chart: nothing is selected, and it sends nothing.

The view type is named `depth-chart`, not `depthChart` as the issue first wrote it: the SDK accepts
view-type names matching `[a-z][a-z0-9-]*` only (as `order-book` before it).

## Metadata

```json
"view": {
  "type": "finance.depth-chart",
  "table": "book",
  "bind": { "symbol": "symbol", "price": "price", "bidSize": "bidSize", "askSize": "askSize" },
  "config": { "range": "levels", "levels": 20, "midLine": true },
  "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "resubscribe",
                               "fields": { "symbol": "id.ticker" } } ] }
}
```

Declared data: `{ "mode": "rows", "window": 105, "sort": { "slot": "price", "dir": "desc" } }`, the
order book's, for the order book's reason: 105 rows is the most one instrument's book can hold at any
point a client can observe (finance-order-book.md, "Metadata"), so a linked subscription always fits
the window, which the draw rule depends on. In rows mode the panel computes the cumulative sums
itself, so no new data mode is needed (#296 scope).

| Slot | Column types | Required | Meaning |
|---|---|---|---|
| `symbol` | `string` | yes | the instrument; the draw rule reads it |
| `price` | `decimal`, `float64` | yes | the level's price (not `int64`, for the order book's reason) |
| `bidSize`, `askSize` | `int64`, `float64`, `decimal` | yes | size resting at that price; above zero means a level on that side, decided exactly (`hasSize`) |

| Option | Type | Default | Meaning |
|---|---|---|---|
| `range` | enum `levels`, `percent` | `levels` | how the price axis is bounded: by a count of levels per side, or by a percentage around the mid |
| `levels` | integer 1..50 | 20 | with `range: levels`, the levels drawn per side (best first) |
| `percent` | number 0.01..100 | 2 | with `range: percent`, the axis spans mid ± this percentage of the mid |
| `midLine` | boolean | true | draw the mid-price line |

| Setting | Type | Scopes | Default |
|---|---|---|---|
| `finance.depthChart.bidColor` | color | global, app, panel | the theme's `--sc-chart-up`, then `--sc-up`, then `#1ea672` |
| `finance.depthChart.askColor` | color | global, app, panel | the theme's `--sc-chart-down`, then `--sc-down`, then `#dc2626` |

The colour resolution is the order book's, moved into one shared helper (`sideColors` in
`src/side-colors.ts`) that both panels call with their own setting ids: a setting that is not a CSS
colour (`CSS.supports('color', …)`) falls back to the theme, never reaches the chart.

An option value outside its declared range or type is not trusted: each is read through a guard
(`levels` an integer clamped to 1..50, `percent` a finite number clamped to 0.01..100, `range` and
`midLine` falling back to their defaults), as the order book reads `levels`.

## The draw rule

The shared one: `bookState(rows, total)` (finance-order-book.md, "The draw rule"; pinned by
`metadata/vectors/packs/finance-book-state.json`, which the simulator's Java oracle runs too). The
chart draws only in the **book** state; **empty** shows "No order book to show" and **select** shows
"Select an instrument", the order book's texts (the constants move to `book-state.ts`, so the two
panels cannot drift). A one-sided book is **select** by that rule, so it shows the message and never
draws half a chart; an empty book shows the empty message. Neither throws (#296 acceptance).

## The model (`depth-model.ts`, pure)

From the rows of a **book** (price descending) and the range options, the model returns either the two
curves or `unplottable`:

1. **Levels.** Bids are the rows with `hasSize(row, 'bidSize')`, best (highest price) first; asks the
   rows with `hasSize(row, 'askSize')`, best (lowest price) first. A gap row is neither.
2. **Numbers.** A chart is drawn in JavaScript numbers: each level's price is `Number(price)`, and
   each size is `Number(size)` (a decimal string; an int64 or float64 arrives as a number). The level
   set was decided exactly, so a size too small for a number still counts as a level (its step adds
   ~0), and the numbers only place the curve.
3. **Mid.** `(bestBid + bestAsk) / 2`.
4. **Range.** `levels`: the first `levels` bids and asks, and the axis spans the lowest shown bid to
   the highest shown ask. `percent`: half-width `h = |mid| × percent / 100`; the bids with price ≥
   `mid − h` and the asks with price ≤ `mid + h`, and the axis spans `mid − h` to `mid + h`. A mid of 0
   has no percentage width (`h = 0`), so it falls back to the `levels` range rather than draw a
   zero-width axis.
5. **Cumulative.** Bids sum from the best bid outward (down in price), asks from the best ask outward
   (up in price), in that order, so the step at each level includes it.
6. **Curves**, each as `[price, cumulative]` points in ascending price, the order a value axis draws:
   - bids: the points from the lowest shown bid to the best bid, drawn with `step: 'start'`, so between
     two prices the curve holds the cumulative of the higher one (the size at or above that price);
   - asks: from the best ask to the highest shown ask, drawn with `step: 'end'`, so between two prices
     it holds the cumulative of the lower one (the size at or below that price);
   - in `percent` range, each curve is extended flat to its axis edge (a point at `mid − h` with the
     total bid size, one at `mid + h` with the total ask size), as depth charts conventionally do; in
     `levels` range the axis edges ARE the outermost levels, so there is nothing to extend.
   A side with no level inside a `percent` range (a spread wider than the range) has no curve: the
   chart shows the other side, or the mid line alone.
7. **Unplottable.** If any number the chart would use (a shown level's price or size, a cumulative
   sum, the mid, `h`) is not finite, the model returns `unplottable` and the panel shows "The book's
   values are too large to chart" instead of the chart. A decimal price that is not a plain decimal
   gives `NaN` here and so is unplottable too. A wrong scale is never drawn.

## Rendering

- The panel's element holds one root (`.sc-fin-dc`, `data-state` = `book`, `select`, `empty` or
  `unplottable`) with a message element and a chart host. Outside **book** the chart host is hidden and
  the message shows; in **book** the reverse. ECharts is initialised on the chart host once, from the
  shared `echarts/*` modules (`LineChart`, `GridComponent`, `TooltipComponent`, `MarkLineComponent`,
  `CanvasRenderer`), as the candlestick imports them, so the bundle carries no second copy (the pack
  preset fails the build on any other import).
- A paint is one `requestAnimationFrame` after a data, setting or theme change, and only while visible;
  a hidden panel paints when shown again (the candlestick's lifecycle). Showing the chart host again
  after a message calls `chart.resize()`, since ECharts measured it hidden.
- The layout (grid, value axes, tooltip, `animation: false`) is set once; each paint replaces the two
  series (`replaceMerge`), the x-axis bounds and the mid `markLine`. The y-axis starts at 0.
- The chart host carries `role="img"` and an `aria-label` such as "Depth chart for SIM00000: best bid
  100.01, best ask 100.03, 10 bid levels, 10 ask levels", written only when it changes, so a screen
  reader hears a summary rather than a canvas. The browser spec reads the same label.
- A paint that throws is reported once through `ctx.reportProblem` and painting stops, as in the
  candlestick and the order book. A theme change re-applies the theme (`chart.setTheme`) and the layout
  and repaints at once. Dispose cancels the frame, removes every listener and the resize observer,
  and disposes the chart.

## Tests

- `depth-model.test.ts`: cumulative sums both sides; the step directions; the `levels` cap; the
  `percent` range including the flat extensions, a side with no level in range, and a mid of 0; exact
  level membership with a tiny decimal size; `unplottable` for an overflowing size, an overflowing sum
  and a non-plain price.
- `depth-chart.test.ts` (SVG renderer, as the candlestick's): the three states and their messages
  (empty, one-sided → select, several symbols → select), unplottable, the series and axis bounds handed
  to ECharts, the mid line on and off, the colours from settings / theme / fallback (an invalid colour
  setting falls back), the aria label written only on change, hidden-then-shown, theme change, a
  throwing paint reported once, dispose releasing every listener.
- The pack kit (`pack.test.ts`): the three kit cases for `finance.depth-chart`.
- `e2e/depth-chart.spec.ts`: the panel declared from metadata alone on the dev harness's `book` table
  (single-instrument `book-sim`) reaches `data-state=book`, draws a canvas, keeps painting, and its
  label names both best prices with the best ask above the best bid.
