# Panel pack type: `finance.depth-ladder`

**Phase:** first public release (#298, ADR-0045 D9). **Pack:** `finance` (`client/packs/finance`,
installed into `webui.packs.dir` like any pack, ADR-0046). The fourth finance panel, reading the
simulator's `book` table (#294), as the order book (#295) and depth chart (#296) do.

## What it shows

A price LADDER for one instrument, the trading-desk pattern known as a DOM or price ladder (CQG's DOM
Trader, Trading Technologies' MD Trader):

- a fixed vertical column of prices, one row per TICK, highest at the top. The prices do not move with
  the market: the quantities move through them, and the column only re-centers (below);
- the resting BID size in a column left of the price and the ASK size right of it; the best bid and
  best ask rows are highlighted;
- the LAST traded price marked on its row;
- an optional VOLUME-AT-PRICE column (the traded volume at each price), left of the bids;
- AUTO-CENTER on the last price, with manual scrolling (wheel, arrows, Page Up/Down) and a
  "Center" control.

It is READ-ONLY in this issue. Clicking a level to place or cancel an order is the defining feature of
a trading ladder, but a pack panel cannot send a command (`PanelContext` offers only
`selection.report`); that contract change is #299. The ladder mounts with the pack's narrowed
context (`read-only-context.ts`, #296/#297), which has no `selection` and only `get`/`watch` of the
settings, so it selects nothing and sends nothing by construction. Note for #299: re-centering moves
prices under a pointer that has not moved, so click-to-trade will need re-centering paused while the
pointer is over the ladder.

The view type is named `depth-ladder`, not `depthLadder` as the issue wrote it: SDK view-type names
match `[a-z][a-z0-9-]*`. Option ids use American spelling (`autoCenter`), as the SDK's `color` and the
pack's `bidColor` do.

## Metadata

```json
"view": {
  "type": "finance.depth-ladder",
  "table": "book",
  "bind": { "symbol": "symbol", "price": "price", "bidSize": "bidSize", "askSize": "askSize",
            "volume": "volume", "last": "last" },
  "config": { "levels": 25, "tickSize": "", "autoCenter": true, "volumeColumn": true },
  "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "resubscribe",
                               "fields": { "symbol": "id.ticker" } } ] }
}
```

Declared data: `{ "mode": "rows", "window": 105, "sort": { "slot": "price", "dir": "desc" } }`, the
order book's, for the order book's reason: 105 rows is the most one instrument's book holds at any
point a client can observe (finance-order-book.md, "Metadata"), so a linked subscription always fits,
which the draw rule depends on. The `book` table has one row per price from the deepest bid to the
deepest ask, GAP prices included; `volume` and `last` are columns of those rows (volume is kept for
prices within 10 × `bookDepth` ticks of the mid, so a price outside the book's rows shows no volume
here).

| Slot | Column types | Required | Meaning |
|---|---|---|---|
| `symbol` | `string` | yes | the instrument; the draw rule reads it |
| `price` | `decimal`, `float64` | yes | the row's price |
| `bidSize`, `askSize` | `int64`, `float64`, `decimal` | yes | resting size at the price; above zero is a level, decided exactly (`hasSize`) |
| `volume` | `int64`, `float64`, `decimal` | no | traded volume at the price; the volume column shows when bound and the option is on |
| `last` | `bool` | no | true on the row of the latest trade; without it there is no last-price mark and auto-center centers on the mid |

| Option | Type | Default | Meaning |
|---|---|---|---|
| `levels` | integer 5..101 | 25 | the most rows shown (the ladder shows fewer when the panel is shorter: "Layout") |
| `tickSize` | string | `""` | the ladder's tick, a positive plain decimal of at most 64 characters (`"0.05"`); empty derives it from the data (below). A STRING, not a number, so it is exact and never an exponent. A non-empty invalid value also derives it, and the caption says so ("tick 0.01, derived: tickSize is not a positive decimal") |
| `autoCenter` | boolean | true | keep the focus in the central band (below); manual scrolling suspends it until "Center" |
| `volumeColumn` | boolean | true | show the volume-at-price column (when `volume` is bound) |

| Setting | Type | Scopes | Default |
|---|---|---|---|
| `finance.depthLadder.bidColor` | color | global, app, panel | the theme's `--sc-chart-up`, then `--sc-up`, then `#1ea672` |
| `finance.depthLadder.askColor` | color | global, app, panel | the theme's `--sc-chart-down`, then `--sc-down`, then `#dc2626` |

Colours resolve through the pack's shared `sideColors` with the CSS check: the ladder paints with the
CSSOM (`style.backgroundColor` on a translucent shading layer behind the best bid and ask sizes, as the
order book's bars), one property at a time. Options are read through guards (`levels` an integer
clamped to 5..101, else 25; `tickSize` a positive plain decimal of at most 64 characters, else
derived; the booleans a boolean, else their default).

## The draw rule

The shared one, `bookState(rows, total)` (finance-order-book.md, "The draw rule"; pinned by
`metadata/vectors/packs/finance-book-state.json`), called with the SUBSCRIPTION's total
(`data.total()`), never the window's length: the ladder draws only in the **book** state; **empty**
shows "No order book to show" and **select** shows "Select an instrument", the texts from
`book-state.ts`. A fourth state, **unplottable**, shows "This book cannot be laddered" (below).

## The ladder model (`ladder-model.ts`, pure)

All price arithmetic is EXACT (`exact.ts`): a value is a scaled BigInt. A price is read from a decimal
string, or a float64 through its shortest decimal form (`String(n)`); a value that is not a plain
decimal (an exponent form, such as a float64 below 1e-6 or from 1e21, whose `String(n)` is `5e-7`),
longer than 64 characters (`MAX_PRICE_LENGTH`: BigInt parsing grows faster than linear, so a longer
string is never parsed), or missing, on ANY row (gap rows included), makes the book **unplottable**:
the ladder shows "This book cannot be laddered" rather than guess. Floor division rounds toward −∞
(BigInt `/` truncates toward zero, so the floor is explicit; a negative price is plottable).

1. **Tick and grid origin.**
   - **Derived** (no valid `tickSize`): the tick is the greatest common divisor of the positive
     differences between adjacent rows' prices, at their common scale, and the grid's ORIGIN is a data
     price (the highest). Every price is then on the grid (`(p − origin) mod tick = 0`) by
     construction, whether or not the rows are contiguous: a table that skips prices (an application's
     own table, a feed that drops deltas, a two-tier partition slice, #304) still lands each size on
     its own price, never a neighbour's. With no positive difference (one row, or several rows of
     one price such as `100.1` and `100.10`), the tick is one unit at the prices' scale (`0.01` for
     `100.00`).
   - **Given** (`tickSize`): the grid is the multiples of the tick from zero; a price belongs to the
     row `floor(p / tick) × tick`.
   - The row of any price `p` is `origin + floor((p − origin) / tick) × tick` (origin 0 for a given
     tick).
2. **Rows and sums.** Each data row lands in its grid row. With a derived tick a grid row has one data
   row, except duplicates of one price. With a given tick that does not divide the prices (the issue's
   case: a 0.05 ladder over a 0.01 book), several do: their values are SUMMED. Only a size `hasSize`
   accepts (above zero, decided exactly) is summed, so a negative, zero or non-numeric size neither
   counts nor cancels; a volume is summed by the same check. A sum of plain decimal strings and integers
   of at most 64 characters each is exact (BigInt); a sum that includes a float64 or a longer decimal is
   numeric (`Number`), the value per value, since the panel sees JS values, not column types. A grid row
   is the best bid if one of its prices is, and the last row if one of its prices is.
3. **Best and last.** The best bid is the highest grid row with a summed bid size; the best ask the
   lowest with a summed ask size. The LAST row is the grid row of a data row whose `last` is true.
   Between two callbacks of one book event a client can observe two marked rows (a price moving up:
   the new row's `true` is sent before the old row's `false`, `MarketFeed.diffBook`) or none (moving
   down); with several, the HIGHEST-priced marked row is the last row; with none, there is no last row
   and the focus falls back to the mid.
4. **The rows shown.** `n` rows, ALWAYS ODD ("Layout": an even `levels` shows `levels − 1`), with
   `h = (n − 1) / 2`: from `anchor + h` ticks at the top down to `anchor − h` at the bottom, the anchor
   in the middle row (25: +12 … −12). A grid row
   outside the book's rows shows no sizes; the price column still continues at the tick, which is
   what makes the ladder a fixed price column.
5. **Centering.** The FOCUS is the last row, or, without one, the MID: the grid row of
   `(bestBid + bestAsk) / 2` (floored toward −∞, so below zero it stays on the bid side as above it).
   - The CENTRAL BAND is the anchor's row ± `b` ticks, with `b = floor((n − 1) / 4)` (25 → 6,
     5 → 1, 7 → 1, 101 → 25). With auto-center on, the anchor holds while `|focus − anchor| ≤ b` ticks
     and moves to the focus when it leaves (a jump that re-centers it exactly). Inside the band the
     prices do not move, so the eye can rest on a price while the quantities change through it.
   - On the FIRST book of a mount, and on a LINK CHANGE (the book's symbol differs from the last
     book's), the anchor is the focus and auto-center resumes (if the option is on).
   - Through an empty or select state with the SAME symbol on both sides (a resync passes through an
     empty frame), the anchor and any suspension are kept.
   - If the tick or the grid origin changes for the same symbol, the anchor is reset to the focus.
6. **Scrolling** moves the anchor (in the book state only; outside it, scrolling and "Center" do
   nothing):
   - The WHEEL is normalised: `deltaY` in pixels (`deltaMode` 0), lines (1, × the row height) or
     pages (2, × the rows shown × the row height) is ACCUMULATED, and the anchor moves one tick per
     row height accumulated, the remainder kept (a trackpad's stream of small events and its momentum
     scroll by distance, not by event count). Up for a negative `deltaY`. A `deltaY` of 0 (a
     horizontal swipe) does nothing. The listener is non-passive and calls `preventDefault`, so the
     panel or the page does not scroll too.
   - ArrowUp / ArrowDown move one tick and PageUp / PageDown `n − 1` ticks, with `preventDefault`.
   - Any scroll that moves the anchor SUSPENDS auto-center. The "Center" control (shown while
     suspended, or always when the option is off) moves the anchor to the focus and, if the option is
     on, resumes auto-center; it then moves focus to the ladder's root (`preventScroll`), since it
     hides itself.

## Values and formatting

- **price**: grid prices at the larger of the tick's and the prices' scale (`toText`): `100.05` for a
  0.05 tick over 2-decimal prices, `7.00` for a 0.25 tick over whole prices at scale 2.
- **sizes and volume**: a grid row with ONE contributor shows it as the order book does (a decimal as
  sent, a number through `Intl.NumberFormat`, scientific below 1e-6); a summed row shows an exact sum
  as plain text at its scale, a numeric sum through `Intl.NumberFormat`, and a non-finite numeric sum
  (`Infinity`) as `—`. No contributor (zero, absent, or not a level) is an empty cell.
- Every value reaches the DOM through `textContent`.

## Layout and rendering

- **Layout.** Every row has a fixed height (`ROW_HEIGHT`, 20 px). The rows shown are
  `n = min(levels, max(5, floor(height / ROW_HEIGHT)))` for the panel's height (the caption and
  header excluded), then made ODD by taking one fewer when even (so the anchor is the middle row and
  5 stays the least), and re-derived when a `ResizeObserver` reports a new height. With no measurable
  height (a hidden or unlaid-out panel), `n` = `levels`, made odd. The
  root has `overflow: hidden`, so the rows shown are exactly the rows visible, the band is visible,
  and the panel never scrolls natively.
- **Rendering.** Plain DOM: the root (`.sc-fin-dl`, `data-state` `book`, `select`, `empty` or
  `unplottable`) persists across states, so focus survives them. In the book state, a table of `n`
  rows created when `n` changes and UPDATED IN PLACE otherwise (text and attributes written only on
  change, as the order book's): a caption ("Depth ladder for SYM", with the tick note when derived
  from an invalid `tickSize`), header cells, and columns [volume] | bid | price | ask. Each row
  carries `data-price`, and `data-best-bid`, `data-best-ask`, `data-last` when they apply. The last
  row's price cell is bold and outlined; the best bid's and best ask's size cells are shaded with the
  bid and ask colours.
- **Accessibility.** The root is focusable (`tabindex=0`), `role="group"`, with an `aria-label`
  "Depth ladder for SYM" written only on change; the arrows and Page keys scroll when it has focus.
  "Center" is a real `<button type="button">`. No `aria-live`: a ladder announcing every size change
  would drown a screen reader.
- **Lifecycle.** A paint is one `requestAnimationFrame` after a data, setting, theme, resize or scroll
  change, and only while visible (several changes within one frame make one paint); a hidden panel
  paints when shown. A paint that throws is reported once and painting stops. Dispose cancels a
  queued frame, removes the DOM, every context listener, the DOM listeners and the
  `ResizeObserver`; an event after dispose queues nothing and throws nothing.
- **Cost.** A paint is linear in the window's rows (105) and touches at most `n` rows (101), writing
  only the cells whose text changed: one changed size makes exactly one text mutation, and a one-tick
  scroll at `n` = 101 writes at most 4 × 101 cells. These COUNTS are pinned in the default suite. The
  issue also asks for smoothness against #224's frame budget (frames over 50 ms under 15%); #224 notes
  that budget is environment-sensitive, so the frame-sampling run is opt-in (`PERF=1`), drives a wheel
  storm at `levels` 101 while the book streams, and its numbers are recorded in the MR with a
  same-machine baseline (the grid's `perf.spec.ts` on the same run). The simulator's default rate
  (50 ticks/s × 10 events) is above the dev harness's (20 × 5); the shell's 100 ms conflation caps
  the paints at 10/s either way.

## Tests

- `exact.test.ts`: reading (plain decimals, float64s, exponent forms refused, 64 and 65 characters),
  compare, add, the floor toward −∞ for negatives, ticks between, toText, a canonical key.
- `ladder-model.test.ts`:
  - the derived tick as a GCD, including non-contiguous rows (`100.06`, `100.03`, `100.01`: every size
    on its own price), one row, and duplicates of one price;
  - a given tick that does not divide the prices (sizes, volumes, best and last merged, exactly), and
    a negative price it does not divide;
  - sums: only `hasSize` values, exact for ≤ 64-character decimals and integers, numeric with a float
    or a 65-character decimal, `—` for a non-finite numeric sum;
  - best bid and ask; the last row, with two marked rows (the higher) and none (the mid);
  - the focus, including a negative one-tick-spread mid;
  - the rows shown (always odd; an even `levels` shows one fewer); the band at `b` and `b + 1` on both
    sides for `n` = 5, 7 and 25; first book, link change (resumes), resync through empty (keeps), tick change (resets);
  - wheel normalisation (a pixel stream accumulates, a line-mode notch, `deltaY` 0 ignored), arrows
    and pages, suspension, Center;
  - unplottable books (an exponent-form price, 65 characters, a missing price on a gap row).
- `depth-ladder.test.ts`:
  - the four states with literal texts and `data-state` values, the message shown and hidden with
    `display`; the SUBSCRIPTION's total at the call site (a whole-looking one-symbol book with a larger
    total is "Select an instrument"; `bookState(rows, rows.length)` turns it red);
  - the rows shown, the price column at the tick, the bid, ask, volume and last cells, best and last
    attributes, the volume column only when bound and on; formatting;
  - layout: `n` from the height (and odd), `levels` as the cap, re-derived on resize;
  - updated in place: a paint with unchanged data makes no DOM mutation but the host paint counter;
    one changed size makes exactly one text mutation; several changes in a frame make one paint; a
    one-tick scroll at 101 rows writes at most 404 cells;
  - wheel, keys (with `preventDefault`) and Center (focus moves to the root); nothing outside the
    book state; an event after dispose queues nothing;
  - colours (including a hostile colour setting falling back), option guards (`tickSize` at 64 and 65
    characters, invalid → derived with the caption note), hidden and theme lifecycle, a throwing paint
    reported once, dispose (frame, listeners, observer);
  - read-only by construction: the narrowed context in the sole mount call, and the module-graph scan
    adapted to a panel with DOM handlers (it keeps the `selection` and indirect-`ctx` bans and allows
    `addEventListener` on the panel's own nodes);
  - values as text (hostile markup); `role="group"`; no `aria-live`.
- `pack.test.ts`: the kit's cases for `finance.depth-ladder`, and the complete parsed declaration as
  one exact literal.
- `e2e/depth-ladder.spec.ts`, with `levels: 5` declared inline (a band of ±1 tick, which the
  simulated harness market leaves within 3 s in every run of a 400-run simulation; at `levels` 25 a
  frozen anchor would pass most runs), sampling the ladder in one `evaluate` over several seconds:
  every sample with a marked row has it inside the band and in the viewport; at least 90% of samples
  have a marked row (none can be observed between an event's callbacks); and the anchor (the middle
  row's `data-price`) takes at least two values. The mutation "the anchor never moves" turns it red.
  Opt-in (`PERF=1`): the frame-sampling run above.
