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

Declared data: `{ "mode": "rows", "window": 104, "sort": { "slot": "price", "dir": "desc" } }`. 104 is
the most rows one instrument's book can hold in the simulator (`2 × bookDepth + 4` at `bookDepth`
50), so a linked subscription always fits the window, which the draw rule below depends on. A table
whose one-instrument book can exceed 104 rows is outside this panel's contract: it shows "select an
instrument" rather than a truncated book.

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
| `finance.orderBook.bidColor` | color | global, app, panel | the theme's `--sc-chart-up` (then `--sc-up`) |
| `finance.orderBook.askColor` | color | global, app, panel | the theme's `--sc-chart-down` (then `--sc-down`) |

## The draw rule (shared by #295, #296, #298)

A pack panel receives rows and a total, never link state (`PanelContext`). So whether the rows are
one instrument's whole book is decided from them alone, by `bookState(rows, total)` in
`client/packs/finance/src/book-state.ts`:

- `total === 0` → **empty**: "No order book for this instrument" (linked to a symbol the source has
  no book for, e.g. outside the simulator's `bookInstruments`);
- exactly one distinct `symbol`, `total === rows.length`, a row with `bidSize > 0` and a row with
  `askSize > 0` → **book**: draw it;
- anything else → **select**: "Select an instrument".

Why each clause (design rounds of #294): an unlinked price-sorted window can hold only the
highest-priced symbol's rows, so one symbol alone is not enough (`total` exposes the rest); a sync
interleaves instruments row by row, so the only one-symbol prefix is a single deepest-ask row (the
bid-and-ask clause refuses it); a link change reaches the client as one frame (#306), so no mixed
window is shown in between. In two-tier mode cross-key order is not kept (#304).

**Two copies, one fixture.** `metadata/vectors/packs/finance-book-state.json` lists observable
states and their verdicts: the prefixes of a two-instrument interleaved sync, a settled two-instrument
window, the price-sorted one-symbol fragment, a single-instrument book, an empty result, gap rows,
missing values. Two implementations run it: `book-state.test.ts` (this helper) and the simulator's
`BookStateOracleVectorTest` (its Java `BookStateOracle`, which `MarketFeedTest` asks after every
delivery). So the server-side proof about which states are reachable and the client's verdict on them
cannot drift. The vector's sizes are int64; exact decimal-size handling is pinned on the TypeScript
side only (`book-state.test.ts`), since the simulator's sizes are int64.

## Behaviour

- Levels: the bids are the rows whose `bidSize` is above zero, the asks those whose `askSize` is; a
  row with both zero (a gap price inside the spread) is not a level. "Above zero" is decided EXACTLY:
  a decimal size is a string and is judged on its digits (a plain decimal, not negative, with a non-zero
  digit), so a tiny positive size is a level and a huge one is not lost, where `Number()` would
  underflow to 0 or overflow to Infinity; a number is above zero by `>`. A missing or non-numeric size
  is no level. The same check is the draw rule's "a bid level and an ask level". At most `levels` per
  side are shown.
- Sizes are shown as sent when decimal (exact), and formatted for the locale when a number. Bars are
  drawn from `Number()` of each size, approximate as a bar may be; a size that overflows to a
  non-finite number turns every bar off for that paint rather than draw a wrong scale. An `int64` size
  beyond 2^53 arrives already rounded by the shell's decoder: its level is still decided correctly
  (it is above zero), only its digits shown are approximate.
- Spread: best ask − best bid, exact. A decimal price is used as sent; a `float64` price
  is read through its shortest decimal form (`String(n)`). Both are scaled to the larger of their two
  scales as integers and subtracted, so the spread shows that scale (`100.10 − 100.0` is `0.10`, never a
  float artefact). A price that is not a plain decimal (an exponent form such as `1e21`, or anything
  non-numeric) leaves the spread blank. The check is a single character scan, not a regex, since the
  price comes from the feed; a 400,000-character near-miss is measured to stay linear.
- Selection: clicking a level, or pressing Enter or Space on its price cell, reports that row through
  `ctx.selection` (for linking); doing it again clears it. Each level's price cell is a toggle button
  (`tabindex="0"`, `role="button"`, `aria-pressed`, `aria-label` "Bid 100.01"), so Tab reaches every
  level and the browser's focus ring shows where. Because a paint rebuilds the table (many times a
  second on a live book), the paint puts focus back on the same level's button.
- Paints are deferred to an animation frame and skipped while the panel is hidden, as the candlestick
  does; a paint that throws is reported as the panel's problem and painting stops.
- Rendering is plain DOM inside the panel element. Text, borders and the selection colour use the
  theme's CSS variables; the bid and ask colours are resolved values (a setting, else the theme's
  up/down token), so a theme change or a colour-setting change schedules a repaint, which re-reads
  them.
- A shell that hands it a series feed is a contract defect, reported, not thrown.

## Tests

- `book-state.test.ts` runs the shared vector.
- `order-book-model.test.ts`: the spread on decimal strings of different scales and on numbers, the
  plain-decimal check and its hostile-input timing, levels, each `sizeBar` mode.
- `order-book.test.ts`: the layout (a level-index row holds the nth bid and the nth ask), the order
  columns, bars and their edge, the `levels` cap, the three states and a link change between books,
  mouse and keyboard selection with `aria-pressed`, focus kept across a repaint, colours from settings
  then tokens, hidden-panel gating, a series feed, a throwing paint, dispose.
- `pack.test.ts`: the kit (`checkPack`) runs every case of every type on the shipped module.
- e2e (dev harness): the panel, from metadata alone, on a single-instrument `book` source draws live
  levels without a problem state. `dev-harness.json` gains a `book-sim` data source
  (`instrumentCount` 1) and a `book` table on it, so one instrument's book draws unlinked.
