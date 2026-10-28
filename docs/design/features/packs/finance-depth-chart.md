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
line marks the mid price. Hovering shows the axis tooltip, which on a value axis snaps to the nearest level: that level's price
and cumulative size (between two levels it can differ from the drawn step's height, and near the ends it
can show a computed edge price). It is a
read-only chart: nothing is selected, and it sends nothing, both by construction (the mount's context has
no `selection`, and of the settings only `get` and `watch`, so no setting can be written: "Tests").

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
`src/side-colors.ts`) that both panels call with their own setting ids and a check of what they can
paint. A setting OR theme token that fails the check is skipped (setting, then tokens, then the fixed
fallback), so an unpaintable value never reaches the DOM or the chart. The order book paints with CSS
and checks `CSS.supports('color', …)`. The depth chart paints on a canvas, which cannot resolve what
CSS can (a custom-property reference such as `var(--brand)`), and a `color` setting accepts any string
(`settings-service.ts`). So it uses `canvasColor` (in `side-colors.ts`, shared since #309 with the
candlestick): the value is assigned to a 2D context's `fillStyle` from two different starting
colours, is paintable only if both land on the same value (an unparseable one leaves each start in
place), and what the chart gets is the canvas's own SERIALISATION of it, never the input. A browser
parses comments inside a colour, so a raw value could carry `;position:fixed` or markup into
ECharts' HTML tooltip; its serialisation (`#010203`) cannot (#309, measured in Chromium and WebKit;
see finance-candlestick.md). Measured in Chromium: `#123456`, `rgb(1, 2, 3)`, `red`,
`hsl(120 50% 50%)`, `transparent` and `currentColor` (as black) pass; `var(--x)` passes `CSS.supports`
but fails the canvas check; `url(/x)`, `red;background:url(x)` and `` fail both. That classification
is the browser's own parsing, measured, not a unit test: the unit tests use a fake 2D context that
parses only hex and `rgb()`, and pin the PANEL's use of the check (a value the check refuses, from a
setting or a token, is skipped down the cascade, including to the secondary `--sc-up` / `--sc-down`
tokens).

An option value outside its declared range or type is not trusted: each is read through a guard in
`depthOptions` (`levels` an integer clamped to 1..50, else 20; `percent` a finite number clamped to
0.01..100, else 2; `range` anything but `percent` is `levels`; `midLine` anything but a boolean is
`true`), as the order book reads `levels`. A table-driven test has one row per guard.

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
3. **Mid.** `(bestBid + bestAsk) / 2`, or `bestBid / 2 + bestAsk / 2` when the sum overflows, so two
   finite prices always have a finite mid.
4. **Range.** `levels`: the first `levels` bids and asks, and the axis spans one SPREAD (best ask −
   best bid, positive by the axis rule below) past the lowest shown bid and past the highest shown
   ask. The margin gives every side a width: with one level a side (`levels: 1`, or a thin book) a side
   would otherwise be a single point, which ECharts draws as nothing (Codex MR re-review). `percent`:
   half-width `h = |mid| × (percent / 100)` (divided first, so the product overflows only where `h`
   itself does); the axis spans `mid − h` to `mid + h`, and the bids with price ≥ `mid − h` and the asks
   with price ≤ `mid + h` are kept (a prefix of each side, best first). A zero `h` (a mid of 0, or a mid
   so small the product underflows, e.g. prices `5e-324` and `1e-323` at 0.01%) falls back to the
   `levels` range rather than draw a zero-width axis.

   Which levels are in range is decided on these RAW edges. Only the DRAWN axis edges are then
   **cleaned** to 15 significant digits, rounded OUTWARD (a lower edge down, an upper edge up), so the
   drawn axis always encloses the raw one and every level kept. Cleaning removes binary noise, so
   `100 − (100.02 − 100.01)` is drawn as 99.99, not 99.99000000000001: ECharts' development build asserts in its
   nice-tick check on some noisy edges (measured: 99.99000000000001 .. 100.04 throws, 99.99 .. 100.04
   does not; the production build does not check). Outward, not nearest: nearest rounding could move
   an edge inside a kept level, and for two adjacent large prices (1e20 and the next float up) pulled
   both margins to 1e20, so `min = max` (Codex design round 5). When the nearest clean value is inward,
   the edge steps one unit of the 15th digit outward; where even that fails, the raw edge is kept (near
   the largest number, where both round to Infinity: tested with an ask of `MAX_VALUE − 2·2^971`).
5. **Cumulative.** Bids sum from the best bid outward (down in price), asks from the best ask outward
   (up in price), in that order, so the step at each level includes it.
6. **Curves**, each as `[price, cumulative]` points in ascending price, the order a value axis draws:
   - bids: the points from the lowest shown bid to the best bid, drawn with `step: 'start'`, so between
     two prices the curve holds the cumulative of the higher one (the size at or above that price);
   - asks: from the best ask to the highest shown ask, drawn with `step: 'end'`, so between two prices
     it holds the cumulative of the lower one (the size at or below that price);
   - in either range, each curve is extended flat to its axis edge (a point at `min` with the
     cumulative of the outermost bid shown, one at `max` with that of the outermost ask shown), as
     depth charts conventionally do. A level exactly on a `percent` edge needs no extension, which
     leaves that side a single point: it is drawn with a marker (`showSymbol` only for a one-point
     side), since a line or area of one point is invisible. The same holds for a side whose points span under 1% of
     the axis (a few pixels at most): the levels margin gives every side a width in PRICE, not in
     pixels, and one bid beside twenty widely spaced asks, or a narrow percent range, can leave a side
     a fraction of a pixel wide (final design review, measured at 0.34 and 0.008 px). Such a side is
     drawn with markers too (`narrow` in `depth-chart-option.ts`; tested with both books).
   - The step directions are ECharts' (`turnPointsIntoStep` in `echarts/lib/chart/line/LineView.js`):
     `'start'` turns at the first point, so from `(x0, y0)` it rises to `y1` and runs at `y1`; `'end'`
     runs at `y0` to `x1`, then turns. The base axis of a value/value grid is x, so the steps run along
     price.
   A side with no level inside a `percent` range has no curve. The best bid and best ask are
   equidistant from the mid, so a spread wider than the range leaves BOTH sides without a curve and
   the chart shows the mid line alone (tested at the drawn pixel: ECharts 6.1.0 draws a mark line on
  an empty series); only floating-point rounding of the raw edges can keep one side
   (bid 1, ask 5, 66.66666666666666%: `mid − h` is 1.0000000000000002, above the bid), which draws that
   side alone. Both are tested.
7. **Unplottable.** The model returns `unplottable`, and the panel shows "This book cannot be
   charted" instead of the chart, when:
   - ANY level's price is not a finite number (not only a shown level's: a range would otherwise drop
     an unreadable price silently and draw the levels around it as if it were not there). A decimal
     price that is not a plain decimal gives `NaN` here, and one too large for a number `Infinity`;
   - a shown cumulative sum, an axis edge, or the axis span `max − min` is not finite: a size that
     overflows a number, a sum of finite sizes that does, `mid ± h` beyond the largest number, a
     `levels` margin that is (an ask of 1.7e308 plus a spread of 0.7e308), or two finite edges an
     infinite distance apart (a levels range over bid −4e307 and ask 4e307 has edges ±1.2e308), which
     ECharts cannot normalise into an axis (Codex MR review; a percent range cannot, since `h` ≤ |mid|);
   - the axis is not valid: the best bid must be below the best ask, and `min < max`. The draw rule
     does not order the sides, so a locked book (best bid = best ask) and a crossed one (best bid above
     best ask, which on one level each would reverse the axis) reach the model; they have no spread to
     draw the sides apart at, so they are unplottable.
   A wrong scale or a zero-width or reversed axis is never drawn. Each case is a test. Within the
   panel's contract (rows price descending) the `min < max` half of the axis check cannot fail: given
   bid below ask, the RAW edges satisfy low < high (levels: lowest bid − spread ≤ best bid < best ask ≤
   highest ask + spread; percent: `h` ≥ 1e-4 × |mid| > 0), and the drawn edges are rounded outward
   from them. Outside the contract it can (asks 3 and 2, then bids 1 and 10: low 9 > high 4), and a
   test pins that it refuses there. The enclosure tests check min < max and that every drawn point
   lies within the axis on Codex's two counterexamples, which are what fail under nearest rounding;
   a sweep of noisy books (8 magnitudes × 4 percentages, both ranges) adds coverage but cannot tell
   nearest from outward rounding on its own. A crossed book with several levels a side, whose axis
   looks valid, is what pins the bid-below-ask rule alone.

   **At extreme magnitudes** three things behave less well than the rules above suggest, none of them
   reachable with realistic prices: ECharts' development build still asserts in its nice-tick check on
   clean edges at tiny magnitudes (the subnormal example, 1e-300 prices; production draws the axis
   with no ticks); the levels margin can be absorbed by rounding when the spread is tiny beside a
   price (bid −2^49 with an ask 0.0625 above), leaving that side one point, drawn with its marker;
   and `outward()` sizes its step from the rounded value, so a lower edge within one 15-digit unit of
   MAX_VALUE keeps its raw value although a clean value below it exists. (Fallback design review,
   round 6, measured each.)

## Rendering

- The panel's element holds one root (`.sc-fin-dc`, `data-state` = `book`, `select`, `empty` or
  `unplottable`) with a message element and a chart host. Outside **book** the chart host is hidden with
  `visibility: hidden` (which keeps its size, so ECharts never measures it at zero, and takes it out of
  the accessibility tree) and the message shows; in **book** the reverse. The message is shown and
  hidden with `style.display` (`flex` / `none`), not the `hidden` attribute, which its inline
  `display:flex` overrides. That left the empty message displayed over the chart, which the browser
  spec found (`toBeHidden`). It did not block the pointer: ECharts' own container is positioned and
  later in the DOM, so it paints above the message (checked by putting the bug back: the spec's
  hit-test still passed). The spec's check that the topmost element at the chart's centre is the
  chart's guards against a future stacking change; `toBeHidden` is what pins this fix.
- ECharts is initialised on the chart host once, from the shared `echarts/*` modules (`LineChart`, `GridComponent`, `TooltipComponent`, `MarkLineComponent`,
  `CanvasRenderer`), as the candlestick imports them, so the bundle carries no second copy (the pack
  preset fails the build on any other import).
- A paint is one `requestAnimationFrame` after a data or setting change, and only while visible. There
  are two ways the chart comes back into view, tested separately:
  - the PANEL is shown again (`ctx.visibility`): `chart.resize()` first, since the panel may have
    resized while hidden, then a paint only if anything changed while hidden (the candlestick's
    lifecycle; tested both ways);
  - the STATE returns to **book** from a message: no resize is needed, since `visibility: hidden` kept
    the host's size, and the next paint draws.
- The layout (grid, value axes, tooltip, `animation: false`) is set once; each paint replaces the two
  series (`replaceMerge`), the x-axis bounds and the mid `markLine`. The y-axis starts at 0. The x
  axis labels its nice ticks but not its two edges, which are computed and can be long numbers.
- The mid line is a `markLine` with `precision: -1`. ECharts rounds a mark line's value to `precision`
  decimals before placing it, 2 by default: a 100.015 mid was drawn on the best ask, and a mid under a
  cent rounded to 0, off the axis, and was not drawn (the fallback code review measured it). A
  negative precision skips the rounding (`MarkLineView` rounds only when `precision >= 0`), so the line
  is placed at the mid at any magnitude; `20`, ECharts' maximum, still misplaced mids below about
  1e-20. A test checks the DRAWN position of the dashed path against `convertToPixel`, for 100.015 and
  0.000123 (red with the default precision); the sub-1e-20 case was measured by the fallback design
  review (bid −3e-21, ask 5e-21: drawn at the mid), not tested: the unit tests run ECharts'
  development build, which asserts in its nice-tick check at that magnitude (tried: the paint
  reports a problem).
- The chart host carries `role="img"` and an `aria-label` such as "Depth chart for SIM00000: best bid
  100.01, best ask 100.03, 10 bid levels, 10 ask levels", written only when it changes, so a screen
  reader hears a summary rather than a canvas. The browser spec reads the same label.
- A paint that throws is reported once through `ctx.reportProblem` and painting stops, as in the
  candlestick and the order book. A theme change re-applies the theme (`chart.setTheme`) and the layout
  at once, and repaints at once while the panel is visible (no blank frame). While it is hidden, the
  repaint returns without drawing and leaves the chart stale, so it is drawn, in the new theme, when
  the panel is shown. Dispose cancels a queued frame, removes every listener, disconnects the resize
  observer, disposes the chart and removes the panel's DOM: four tests, one each.

## Tests

- `depth-model.test.ts`: cumulative sums on both sides; the curves in ascending price, extended to
  the edges; the `levels` cap and its one-spread margin (one level a side has a width); cleaned axis
  edges; the `percent` range including the flat extensions, a level on the edge, both sides out of
  range, the rounding case that keeps one side (bid 1, ask 5 at 66.66666666666666%), outward-rounded
  edges (Codex's 1.000000000000004 / 5.000000000000004 case, adjacent large prices, a noisy sweep,
  and edges still clean after the outward step), the raw-edge fallback near MAX_VALUE, a mid of 0 and
  an underflowing `h`; rows outside the price-descending contract refused by `min < max`; exact level
  membership with a tiny decimal size; an overflow-safe mid; and one test per `unplottable` case: an
  overflowing size, an overflowing sum, a non-plain price (outside the shown levels too), an
  overflowing plain-decimal price, a non-finite float64 price, an overflowing `percent` edge, an
  overflowing `levels` margin, an infinite axis span, a locked book, a crossed book with one level and
  with several.
- `depth-chart.test.ts` (SVG renderer, as the candlestick's; a fake 2D context parses colours the way a
  canvas does, for hex and `rgb()`): the series, steps, axis bounds and mid line handed to ECharts; the
  rendering contract (filled areas, a y axis from 0, an axis tooltip, `role="img"`); read-only BY
  CONSTRUCTION (design round 6): the mount never receives the shell's context, only a new object of
  the members a read-only panel uses (`data`, `bound`, `options`, `theme`, `visibility`, a bound
  `reportProblem`, and `settings` reduced to `get` and `watch`, so `set` and `reset`, which persist,
  are out of reach: design round 7; `narrowContext`, in `read-only-context.ts` since #297 shares it
  with the tape), on a plain prototype, so no code after that point has a reference through which
  `ctx.selection` could be reached by any route (a computed key, `Object.values`, a cast, an alias).
  A test pins the object's exact keys, that building it never reads `selection`, and the wiring (the
  only call of `mount` passes `narrowContext(ctx)`, and `mount` takes the narrow type); handing the
  mount the full context, or adding `selection` to the narrow one, turns it red. Two earlier checks
  remain as extra evidence, not the proof: a source scan of the panel's local import graph (no
  `selection` in code, no handler registration), and a run-time count of `ctx.selection` reads while
  every ECharts and ZRender pointer event is dispatched at every drawn element and at ZRender itself;
  a one-point side
  drawn with a marker and a wider side without; a
  whole-looking one-symbol book whose subscription total is larger than the window (the panel passes
  the subscription's total to the draw rule, not the window's length); the mid line off; the percent range; following the feed; the label
  written only on change; each message state (empty, one-sided both ways, several symbols,
  unplottable) with its exact text as a literal, the chart hidden and no problem; a book that goes
  one-sided and back; the option guards, one row per guard; the colours (setting, primary token,
  secondary token, an unpaintable primary token yielding to a paintable secondary one, fallback, a non-colour setting, and a `var()` setting and token the canvas cannot
  paint); a colour setting change; a theme change, visible and hidden, each asserting `setTheme` and
  the layout re-applied with `notMerge`; the panel shown again resizing the chart; the state
  returning to a book needing no resize; a series feed reported; a throwing paint reported once; and
  dispose (listeners, the queued frame, the resize observer, the chart and its DOM).
- The pack kit (`pack.test.ts`): TWO kit cases for `finance.depth-chart` (every slot bound, every value
  absent): all four slots are required, and the kit adds "only the required slots bound" only when a
  slot is optional (`check-pack.ts`).
- `e2e/depth-chart.spec.ts`: the panel declared from metadata alone on the dev harness's `book` table
  (single-instrument `book-sim`) reaches `data-state=book` with the message hidden, draws a sized
  canvas that nothing covers, shows the axis tooltip naming the series on hover (red with the tooltip
  turned off), keeps painting, and its label names both best prices with the best ask above the best
  bid.
