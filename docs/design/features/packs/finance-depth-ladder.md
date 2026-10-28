# Panel pack type: `finance.depth-ladder`

**Phase:** first public release (#298, ADR-0045 D9). **Pack:** `finance` (`client/packs/finance`,
installed into `webui.packs.dir` like any pack, ADR-0046). The fourth finance panel, reading the
simulator's `book` table (#294), as the order book (#295) and depth chart (#296) do.

## What it shows

A price LADDER for one instrument, the trading-desk pattern known as a DOM or price ladder (CQG's DOM
Trader, Trading Technologies' MD Trader):

- a fixed vertical column of prices, one row per TICK, highest at the top. The prices do not move with
  the market: the quantities move through them, and the column only re-centres (below);
- the resting BID size in a column left of the price and the ASK size right of it; the best bid and
  best ask rows are highlighted;
- the LAST traded price marked on its row;
- an optional VOLUME-AT-PRICE column (the traded volume at each price), left of the bids;
- AUTO-CENTRE on the last price, with manual scrolling (wheel, arrows, Page Up/Down) and a
  "Centre" control.

It is READ-ONLY in this issue. Clicking a level to place or cancel an order is the defining feature of
a trading ladder, but a pack panel cannot send a command (`PanelContext` offers only
`selection.report`); that contract change is #299. The ladder mounts with the pack's narrowed
context (`read-only-context.ts`, #296/#297), which has no `selection` and only `get`/`watch` of the
settings, so it selects nothing and sends nothing by construction.

The view type is named `depth-ladder`, not `depthLadder` as the issue wrote it: SDK view-type names
match `[a-z][a-z0-9-]*`.

## Metadata

```json
"view": {
  "type": "finance.depth-ladder",
  "table": "book",
  "bind": { "symbol": "symbol", "price": "price", "bidSize": "bidSize", "askSize": "askSize",
            "volume": "volume", "last": "last" },
  "config": { "levels": 25, "tickSize": "", "autoCentre": true, "volumeColumn": true },
  "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "resubscribe",
                               "fields": { "symbol": "id.ticker" } } ] }
}
```

Declared data: `{ "mode": "rows", "window": 105, "sort": { "slot": "price", "dir": "desc" } }`, the
order book's, for the order book's reason: 105 rows is the most one instrument's book holds at any
point a client can observe (finance-order-book.md, "Metadata"), so a linked subscription always fits,
which the draw rule depends on. The `book` table has one row per price from the deepest bid to the
deepest ask, GAP prices included, so the rows are already contiguous at the tick; `volume` and `last`
are columns of those rows (volume is kept for prices within 10 × `bookDepth` ticks of the mid, so a
price outside the book's rows shows no volume here).

| Slot | Column types | Required | Meaning |
|---|---|---|---|
| `symbol` | `string` | yes | the instrument; the draw rule reads it |
| `price` | `decimal`, `float64` | yes | the row's price |
| `bidSize`, `askSize` | `int64`, `float64`, `decimal` | yes | resting size at the price; above zero is a level, decided exactly (`hasSize`) |
| `volume` | `int64`, `float64`, `decimal` | no | traded volume at the price; the volume column shows when bound and the option is on |
| `last` | `bool` | no | true on the row of the latest trade; without it there is no last-price mark and auto-centre centres on the mid |

| Option | Type | Default | Meaning |
|---|---|---|---|
| `levels` | integer 5..101 | 25 | rows shown (the ladder's height in ticks) |
| `tickSize` | string | `""` | the ladder's tick, a positive plain decimal (`"0.05"`); empty or invalid derives it from the data (below). A STRING, not a number, so it is exact and never an exponent |
| `autoCentre` | boolean | true | keep the last price in the central band (below); manual scrolling suspends it until "Centre" |
| `volumeColumn` | boolean | true | show the volume-at-price column (when `volume` is bound) |

| Setting | Type | Scopes | Default |
|---|---|---|---|
| `finance.depthLadder.bidColor` | color | global, app, panel | the theme's `--sc-chart-up`, then `--sc-up`, then `#1ea672` |
| `finance.depthLadder.askColor` | color | global, app, panel | the theme's `--sc-chart-down`, then `--sc-down`, then `#dc2626` |

Colours resolve through the pack's shared `sideColors` with the CSS check (the ladder paints with the
CSSOM, `style.color`, one property at a time). Options are read through guards (`levels` an integer
clamped to 5..101, else 25; `tickSize` a positive plain decimal of at most 64 characters, else
derived; the booleans a boolean, else their default).

## The draw rule

The shared one, `bookState(rows, total)` (finance-order-book.md, "The draw rule"; pinned by
`metadata/vectors/packs/finance-book-state.json`): the ladder draws only in the **book** state;
**empty** shows "No order book to show" and **select** shows "Select an instrument", the texts from
`book-state.ts`.

## The ladder model (`ladder-model.ts`, pure)

All price arithmetic is EXACT: prices are decimal strings (or float64s through their shortest decimal
form, `String(n)`), held as scaled BigInts at the larger scale of the values involved. A price that is
not a plain decimal, or longer than 64 characters (`MAX_PRICE_LENGTH`), is UNPLOTTABLE: the ladder
shows "This book cannot be laddered" rather than guess (the depth chart's precedent).

1. **Tick.** The `tickSize` option when valid; else the smallest positive difference between two
   adjacent rows' prices (the book's rows are contiguous at the tick, gaps included, so this IS the
   tick). A book of one row has no difference: its tick is `1` at the row's scale (`0.01` for
   `100.00`), so a one-row ladder still draws.
2. **Grid.** Every price `p` belongs to the grid row `floor(p / tick) × tick`, exactly. With the
   derived tick every price is on the grid. With a `tickSize` that does NOT divide the prices (the
   issue's case: a 0.05 ladder over a 0.01 book), several prices fall into one grid row: their sizes
   and volumes are SUMMED (exactly for decimal strings and integers, numerically for float64s, and
   numerically if they mix), the row is the best bid or ask if any of its prices is, and it is the
   last row if any of its prices is.
3. **Best and last.** The best bid is the highest grid row with a bid size above zero; the best ask
   the lowest with an ask size above zero. The last row is the grid row of the price whose `last` is
   true (at most one: the simulator marks exactly one row).
4. **The window of rows shown.** `levels` grid rows, from `anchor + h` down to `anchor − h` (with
   `h = floor(levels / 2)` ticks; an even `levels` shows one more row below). A grid row outside the
   book's rows shows no sizes; the column of prices still continues at the tick, which is what makes
   the ladder a fixed price column.
5. **Centring.** The FOCUS is the last row, or, without one (no `last` slot, or no trade yet), the mid:
   the grid row at `floor((bestBid + bestAsk) / 2 / tick) × tick`.
   - On the first book, and whenever the instrument changes (a link change), the anchor is the focus.
   - With auto-centre on, the anchor moves to the focus only when the focus leaves the CENTRAL BAND,
     the middle half of the rows shown (rows `levels/4` to `3·levels/4` from the top). Inside the band
     the prices do not move, so the eye can rest on a price while the quantities change through it;
     a jump re-centres it exactly.
   - With auto-centre off (the option, or suspended by a manual scroll), the anchor stays.
6. **Scrolling** moves the anchor: a wheel notch by one tick per event in the direction of
   `deltaY` (up for a negative `deltaY`), ArrowUp/ArrowDown by one tick, PageUp/PageDown by
   `levels − 1` ticks. Any scroll SUSPENDS auto-centre; the "Centre" control (shown only while
   suspended, or when the option is off) moves the anchor to the focus and, if the option is on,
   resumes auto-centre.

## Rendering

- Plain DOM, a fixed table of `levels` rows created once per book and UPDATED IN PLACE (text and
  attributes written only on change, as the order book's): columns [volume] | bid | price | ask.
  Each row carries `data-price`, and `data-best-bid`, `data-best-ask`, `data-last` when they apply.
  The price cell of the last row is bold and outlined; the best bid's and best ask's size cells are
  shaded with the bid and ask colours.
- The root is focusable (`tabindex=0`) with an `aria-label` "Depth ladder for SYM", written only on
  change; the arrows and Page keys scroll when it has focus. The "Centre" control is a real
  `<button type="button">`. No `aria-live`: a ladder announcing every size change would drown a
  screen reader.
- A paint is one `requestAnimationFrame` after a data, setting or theme change, and only while
  visible; a hidden panel paints when shown. A scroll repaints at once (on its frame). A paint that
  throws is reported once and painting stops. Dispose removes the DOM and every listener.
- **Cost.** A paint touches at most `levels` rows (101), and only the cells whose text changed; the
  model is linear in the window's rows (105). The issue asks that the ladder stay smooth at the
  simulator's default rate against #224's budget (frames over 50 ms under 15% of frames). That
  budget is environment-sensitive (#224: it does not hold for the grid on a loaded dev machine), so,
  as `perf.spec.ts` is, the ladder's frame-sampling check is opt-in (`PERF=1`) and its measured
  numbers are recorded in the MR.

## Tests

- `ladder-model.test.ts`: the derived tick (and a one-row book); the grid with a tick that does not
  divide the prices (sizes, volumes, best and last summed or merged into grid rows, exactly); best bid
  and ask; the last row; the focus (last, else mid); centring (first book, a symbol change, the
  central band's edges, a jump, auto-centre off); scrolling by notch, arrow and page, and suspension;
  unplottable prices (non-plain, 65 characters) and the 64-character bound; exact arithmetic beyond a
  double.
- `depth-ladder.test.ts`: the three states and the unplottable message; `levels` rows with the
  price column at the tick; the bid, ask, volume and last cells; the volume column only when bound and
  on; best and last attributes; updated in place (a paint with unchanged data makes no DOM mutation
  but the host paint counter; the nodes persist); wheel, keys and the Centre control; colours,
  option guards, hidden and theme lifecycle, a throwing paint reported once, dispose; read-only by
  construction (the narrowed context in the sole mount call, and the module-graph scan); values as
  text; no `aria-live`.
- `pack.test.ts`: the kit's cases for `finance.depth-ladder`, and the complete parsed declaration as
  one exact literal.
- `e2e/depth-ladder.spec.ts`: the panel declared from metadata alone on the dev harness's `book` table
  draws a ladder; while auto-centre is on, the row marked last stays inside the central band as trades
  move it, and the last price changes over the run (it follows trades). Opt-in (`PERF=1`), the same
  run samples frame times for 3 s and asserts the #224 budget.
