# Panel pack type: `finance.order-book`

**Phase:** first public release (#295, ADR-0045 D9). **Pack:** `finance` (`client/packs/finance`,
installed into `webui.packs.dir` like any pack, ADR-0046). The first of the finance pack's book
panels (#295 order book, #296 depth chart, #298 depth ladder), all reading the simulator's `book`
table (#294) or any table of the same shape.

## What it shows

The bid and ask levels of ONE instrument, side by side, best levels at the top: bids on the left
(orders, size, price, best = highest), asks on the right (price, size, orders, best = lowest), one row
per level index, so the best bid and best ask share the first row. Between the header and the levels
is the spread (best ask − best bid, below). Each size cell carries a bar behind it; a level can be
selected with the mouse or the keyboard.

## Metadata

```json
"view": {
  "type": "finance.order-book",
  "table": "book",
  "bind": { "symbol": "symbol", "price": "price", "bidSize": "bidSize", "askSize": "askSize",
            "bidOrders": "bidOrders", "askOrders": "askOrders" },
  "config": { "levels": 10, "sizeBar": "level" },
  "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "resubscribe",
                               "fields": { "symbol": "id.ticker" } } ] }
}
```

Declared data: `{ "mode": "rows", "window": 105, "sort": { "slot": "price", "dir": "desc" } }`. 105 is
the most rows one instrument's book can hold at any point a client can observe, at the simulator's
maximum `bookDepth` 50: `2 × bookDepth + 4` (104) between events, and one more mid-event, because an
event's inserts are sent before its deletes and a pop followed by a forced narrowing shifts the whole
window one tick (the code review measured 67 such events in 2,000,000).
`OrderBookMarketTest.aBookHoldsAtMostTwoDepthPlusFiveRowsEvenMidEvent` pins both bounds, settled and
mid-event. So a linked subscription always fits the window, which the draw rule below depends on. A
table whose one-instrument book can exceed 105 rows is outside this panel's contract: it shows
"select an instrument" rather than a truncated book.

| Slot | Column types | Required | Meaning |
|---|---|---|---|
| `symbol` | `string` | yes | the instrument; the draw rule reads it |
| `price` | `decimal`, `float64` | yes | the level's price (displayed as sent: a decimal keeps its scale). Not `int64`: the shell decodes an int64 to a JavaScript number, so one beyond 2^53 arrives rounded and two prices could collapse into one |
| `bidSize`, `askSize` | `int64`, `float64`, `decimal` | yes | size resting at that price; above zero means a level on that side, decided exactly (below) |
| `bidOrders`, `askOrders` | `int64` | no | order count at that price; each side shows its column when its own slot is bound |

| Option | Type | Default | Meaning |
|---|---|---|---|
| `levels` | integer 1..50 | 10 | levels shown per side |
| `sizeBar` | enum `level`, `cumulative`, `none` | `level` | the bar behind each size: that level's size, the running total from the best level, or none. Bars scale to the largest value shown on either side |

| Setting | Type | Scopes | Default |
|---|---|---|---|
| `finance.orderBook.bidColor` | color | global, app, panel | the theme's `--sc-chart-up`, then `--sc-up`, then `#1ea672` |
| `finance.orderBook.askColor` | color | global, app, panel | the theme's `--sc-chart-down`, then `--sc-down`, then `#dc2626` |

## The draw rule (shared by #295, #296, #298)

A pack panel receives rows and a total, never link state (`PanelContext`). So whether the rows are
one instrument's whole book is decided from them alone, by `bookState(rows, total)` in
`client/packs/finance/src/book-state.ts`:

- `total === 0` → **empty**: "No order book to show". The wording is true in every case that gives a
  zero total: linked to a symbol the source has no book for (e.g. outside the simulator's
  `bookInstruments`), the moment after mount before the first frame, and between a resync's clear and
  its image (#294: a client may see that state);
- exactly one distinct `symbol`, `total === rows.length`, a row with `bidSize > 0` and a row with
  `askSize > 0` → **book**: draw it;
- anything else → **select**: "Select an instrument".

Why each clause (design rounds of #294): an unlinked price-sorted window can hold only the
highest-priced symbol's rows, so one symbol alone is not enough (`total` exposes the rest); a sync
interleaves instruments row by row, so the only one-symbol prefix is a single deepest-ask row (the
bid-and-ask clause refuses it); a link change reaches the client as one frame (#306), so no mixed
window is shown in between. In two-tier mode cross-key order is not kept (#304).

**Two copies, one fixture.** `metadata/vectors/packs/finance-book-state.json` lists observable
states and their verdicts: sync prefixes 1, 2 and 6 of a two-instrument interleaved image, a settled
two-instrument window, the price-sorted one-symbol fragment, a single-instrument book, an empty
result, gap rows, missing sizes on either side, and missing symbols. Two implementations run it:
`book-state.test.ts` (this helper) and the simulator's `BookStateOracleVectorTest` (its Java
`BookStateOracle`, which `MarketFeedTest` asks after every delivery). A change to a clause the vector
pins (the total, one string symbol, a bid level and an ask level, a missing size being no level)
fails one side; each was mutated in both languages and went red. The vector's sizes are int64 and the
Java runner refuses any other value type (no coercion); exact decimal-size handling is pinned on the
TypeScript side only (`book-state.test.ts`), since the simulator's sizes are int64.

## Behaviour

- Levels: the bids are the rows whose `bidSize` is above zero, the asks those whose `askSize` is; a
  row with both zero (a gap price inside the spread) is not a level. "Above zero" is decided EXACTLY:
  a decimal size is a string and is judged on its digits (a plain decimal, not negative, with a non-zero
  digit), so a tiny positive size is a level and a huge one is not lost, where `Number()` would
  underflow to 0 or overflow to Infinity; a number is above zero by `>`. A missing or non-numeric size
  is no level. The same check is the draw rule's "a bid level and an ask level". At most `levels` per
  side are shown.
- Sizes are shown as sent when decimal (exact), and formatted for the locale when a number: fixed
  notation from the number's shortest decimal form, or scientific notation for a non-zero size below
  1e-6 (a fixed format with 20 fraction digits would show a positive `1e-21` as "0"). Bars are
  drawn from `Number()` of each size, approximate as a bar may be; a size that overflows to a
  non-finite number turns every bar off for that paint rather than draw a wrong scale. An `int64` size
  beyond 2^53 arrives already rounded by the shell's decoder: its level is still decided correctly
  (it is above zero), only its digits shown are approximate.
- Spread: best ask − best bid, exact. A decimal price is used as sent; a `float64` price
  is read through its shortest decimal form (`String(n)`). Both are scaled to the larger of their two
  scales as integers and subtracted, so the spread shows that scale (`100.10 − 100.0` is `0.10`, never a
  float artefact). A price that is not a plain decimal (an exponent form such as `1e21`, or anything
  non-numeric) leaves the spread blank, and so does a price longer than 64 characters
  (`MAX_PRICE_LENGTH`): no price is that long, and BigInt parsing grows faster than linear (measured
  at ~150 ms for 400,000 digits). The checks are single character scans, not regexes, since the values
  come from the feed. Their cost is pinned as a growth ratio of CPU time, not a wall-clock bound
  (the full parallel suite slowed a 3 ms scan to 1.2 s and failed a 1 s bound, and under load a
  wall-clock ratio skews too, since a long run is preempted more often than a short one): 32× the
  input must cost under 180× the CPU time, fastest of seven alternating runs. Linear code measures
  ~32×; a quadratic scan (mutated in) measures ~900× and fails.
- **Rendering in place** (design round 3). A live book paints about ten times a second (the shell's
  100 ms cadence). Rebuilding the table on each paint lost real mouse clicks (a press whose mousedown
  and mouseup straddle a paint lands on two different elements), moved focus, re-announced to screen
  readers and defeated text selection. So the table is built once when the state becomes **book**,
  its level rows persist, and a paint only changes their text and attributes, and only those that
  changed: writing even the same text collapses a selection inside it, and writing the same attribute
  (including `hidden`, `tabindex` and `data-state`) is still a DOM mutation a screen reader's buffer
  hears. So text, attributes and those properties are compared before they are written; inline
  styles are written through `style.setProperty`, which by CSSOM makes no mutation for an unchanged
  value (measured in Chromium: 0 mutations for same-value writes, 1 for a change). A repaint with
  unchanged data makes NO DOM mutation except the host's `data-sc-paints` counter (read by the
  browser spec to tell a live feed from a mount; outside the book's content), pinned by a
  `MutationObserver` test over the whole host, and an unchanged price,
  size or count keeps a selection across paints. Rows are added or
  removed only at the TAIL when the depth changes, so the rows above stay the same nodes. A cell's
  meaning is its position (side, level index): a click selects the level shown there at the moment of
  the click, which on a moving book is the one under the pointer.
- **Selection**: activating a level selects it and reports that row through `ctx.selection` (for
  linking); activating it again clears it (`null`). There is ONE activation path, the click: a mouse
  click on any cell of the level, or the level button's own click, which the browser fires for Enter
  and Space and which a screen reader's press (VoiceOver, NVDA and JAWS browse mode) and voice control
  also produce (all with `detail` 0, and no keydown reaches the page for the last three). So the panel
  never handles Enter or Space itself. The one click it ignores is the second of a double-click
  (`detail` 2 or more): a double-click is one press of the level, not a select then a clear. A selection whose level
  leaves the BOOK (traded away, or a link change to another book) is cleared and `null` is reported;
  one merely pushed beyond the `levels` cap stays selected, since it is still a level. While no book
  is drawn (the **select** and **empty** states) the selection is kept, not cleared: a resync passes
  through an empty frame between its clear and its image, and clearing there would drop the user's
  selection on every resync. It is checked again when a book is next drawn (pinned: selected →
  empty → select → book reports nothing, and a resync whose image lacks the level reports `null`
  once the book returns).
- **Keyboard**: each level's price cell holds a real `<button type="button">` (a `<td>` keeps its cell
  role) with `aria-pressed` and an `aria-label` such as "Bid 100.01". The buttons are ONE tab stop (a
  roving `tabindex`, as the core grid has one focused cell, tables.md T23): Tab enters the book at the
  current position, Arrow Up and Down move between levels on a side, Arrow Left and Right switch
  sides at the same level (or to the other side's last level when it is shorter), and focus that arrives any other way (a click, a screen reader) moves the tab stop with it.
  The buttons' style resets are targeted (no `all:unset`, which would reset `outline` too), so the
  browser's focus ring shows (WCAG 2.4.7, checked in the e2e). An empty level's button is
  `display:none`, so it is neither rendered nor announced. Focus stays on its button across paints
  because the button persists. If its level goes (its row removed, or its side emptied at that index),
  focus moves to the nearest level that exists (same side, else the other; same index, else the last),
  with `preventScroll`, so it stays in the book and never scrolls the panel. When the state leaves
  **book** (to select or empty) the table is replaced by the message and focus falls back to the
  document, as for any removed control.
- Paints are deferred to an animation frame and skipped while the panel is hidden, as the candlestick
  does; a paint that throws is reported as the panel's problem and painting stops.
- Styling: text, borders and the selection colour use the theme's CSS variables; the bid and ask
  colours are resolved values (a setting, else the theme's up/down token), so a theme change or a
  colour-setting change schedules a paint, which re-reads them. A colour reaches the DOM only through
  the CSSOM's colour properties (`style.color`, `style.backgroundColor`, never the `background`
  shorthand, which would accept a `url()` or a gradient), never concatenated into a style string. A
  setting that is not a colour (`CSS.supports('color', …)`) falls back to the theme, rather than leave
  the previous colour on the persistent cells (since #296 the check is the shared `sideColors` helper's,
  and a theme token that fails it is skipped too, down to the fixed fallback): a colour
  setting is any string, and an app-scope value reaches every user, so a value such as
  `red;position:fixed` must be dropped whole, not injected.
- A shell that hands it a series feed is a contract defect, reported, not thrown.

## Tests

- `book-state.test.ts` runs the shared vector.
- `order-book-model.test.ts`: the spread on decimal strings of different scales and on numbers, the
  plain-decimal check and its hostile-input timing, levels, each `sizeBar` mode.
- `order-book.test.ts`: the layout (a level-index row holds the nth bid and the nth ask), the order
  columns per side, bars and their edge, a hostile colour setting, the `levels` cap, the three states
  and a link change between books; in-place rendering (a press spanning a paint still clicks: the same
  node), selection and its clearing when the level leaves the book but not when it passes the cap,
  the keyboard (real buttons, one tab stop, arrows, activation through the click alone: a `detail` 0
  click toggles once, a double-click's second click is ignored),
  focus kept across paints and moved when its level goes; colours from settings then tokens, theme
  and setting repaints, hidden-panel gating, a series feed, a throwing paint, dispose.
- `pack.test.ts`: the kit (`checkPack`) runs every case of every type on the shipped module.
- e2e (dev harness): the panel, from metadata alone, on a single-instrument `book` source draws live
  levels without a problem state; a mouse press held across several live paints selects; the keyboard
  selects a level. `dev-harness.json` gains a `book-sim` data source
  (`instrumentCount` 1) and a `book` table on it, so one instrument's book draws unlinked.
