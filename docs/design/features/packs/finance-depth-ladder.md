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

Clicking a level to trade is the defining feature of a trading ladder. It needs a pack panel to be
able to send a command, which contract 2 adds (ADR-0048, #299): the ladder declares `buy` and `sell`
intents, and an application that maps them gets click-to-trade ("Click to trade", below). Without a
mapping the ladder is read-only, as #298 shipped it. The other finance panels keep the pack's narrowed
read-only context (`read-only-context.ts`, #296/#297) or a context without `commands`; only the ladder's
mount receives `commands` (ADR-0048 D4).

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
| `tickSize` | string | `""` | the ladder's tick, a positive plain decimal of at most 64 characters (`"0.05"`); empty derives it from the data (below). A STRING, not a number, so it is exact and never an exponent. A non-empty invalid value also derives it, and the caption says so ("tick 0.01 (derived: tickSize is not a positive decimal) · Depth ladder for SYM") |
| `autoCenter` | boolean | true | keep the focus in the central band (below); manual scrolling suspends it until "Center" |
| `volumeColumn` | boolean | true | show the volume-at-price column (when `volume` is bound) |

| Setting | Type | Scopes | Default |
|---|---|---|---|
| `finance.depthLadder.bidColor` | color | global, app, panel | the theme's `--sc-chart-up`, then `--sc-up`, then `#1ea672` |
| `finance.depthLadder.askColor` | color | global, app, panel | the theme's `--sc-chart-down`, then `--sc-down`, then `#dc2626` |

Colours resolve through the pack's shared `sideColors` with the CSS check: the ladder paints with the
CSSOM, one property at a time: each colour is a custom property on the root (`--sc-fin-dl-bid`,
`--sc-fin-dl-ask`, through `style.setProperty`), which the panel's own static stylesheet mixes into a
translucent shading of the best bid and ask cells (`color-mix`). The stylesheet interpolates no value
(the page CSP's `style-src` allows inline styles, `tools/csp/csp.mjs`). Options are read through guards (`levels` an integer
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
decimal (an exponent form: a float64 below 1e-6 or from 1e21 reads as one, `String(5e-7)` being
`5e-7`),
longer than 64 characters (`MAX_PRICE_LENGTH`: BigInt parsing grows faster than linear, so a longer
string is never parsed), or missing, on ANY row (gap rows included), makes the book **unplottable**:
the ladder shows "This book cannot be laddered" rather than guess. Floor division rounds toward −∞
(BigInt `/` truncates toward zero, so the floor is explicit; a negative price is plottable).

1. **Tick and grid origin: a RUNNING grid per symbol** (design round 2: a grid re-derived per frame
   moved with the market, since the deepest ask moves about 6.6 times a second, and would have reset
   the anchor on most paints).
   - **Derived** (no valid `tickSize`): the ORIGIN is the first price seen for the symbol, and the
     tick is the greatest common divisor of every `p − origin` seen since, at their common scale. It
     only ever REFINES (a GCD of more differences divides the previous one), so every earlier grid
     price stays on the grid, and a table that skips prices (an application's own table, a feed that
     drops deltas, a two-tier partition slice, #304) still lands each size on its own price, never a
     neighbour's. The GCD ACCUMULATOR is kept separately from the tick shown: it is 0 until a
     non-zero difference arrives, and until then the tick is a PLACEHOLDER of one unit at the price's
     scale (`0.01` for `100.00`), derived when needed and never stored or fed back into the GCD (round
     3: fed back, a one-price first book locked a 0.05 book at 0.01 for the session). Only BOOK-state
     frames feed the grid (a select frame can hold another symbol's rows). Both reset on a link change
     (a different symbol); a refinement lasts until then, so one stray finer print keeps the finer
     tick and one noisy float price keeps the book unplottable, with the caption and `tickSize` as
     the remedy (the panel keeps the refined grid an implausible-span frame returns, so the book does
     not flicker back as the noisy price leaves the window; on a link change into a noisy book, that
     grid is kept with no anchor). The tick is always shown in the caption.
   - **Given** (`tickSize`): the grid is the multiples of the tick from zero; a price belongs to the
     row `floor(p / tick) × tick`. It never changes.
   - The row of any price `p` is `origin + floor((p − origin) / tick) × tick` (origin 0 for a given
     tick), computed ENTIRELY in BigInt (`floorOnGrid`): a tick count through a `Number` rounds beyond
     2^53 ticks, which a given tick of `0.00000001` reaches at 90,071,992.55 (MR review). `Number`
     tick counts are used only for comparisons (the band, the span).
   - **Implausible span**: a derived tick so fine that the book's prices span more than 1,000,000
     ticks (float noise: a feed walking `p += 0.01` as float64s sends `100.02000000000001`, deriving a
     tick of 1e-14) makes the book unplottable, with "This book cannot be laddered: set tickSize". The
     `tickSize` option is the remedy for any float-priced feed.
   - The price column's display scale is likewise a running maximum per symbol.
2. **Rows and sums.** Each data row lands in its grid row. With a derived tick a grid row has one data
   row, except duplicates of one price. With a given tick that does not divide the prices (the issue's
   case: a 0.05 ladder over a 0.01 book), several do: their values are SUMMED. Only a size `hasSize`
   accepts (above zero, decided exactly) is summed, so a negative, zero or non-numeric size neither
   counts nor cancels; a volume is summed by the same check (above zero; an infinite one shows `—`, as
   an infinite size does). How a sum is computed and shown is in
   "Formatting" (a sum is exact when `exact()` reads every contributor). A
   grid row is the best bid if one of its prices is, and the last row if one of its prices is.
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
     book's), the anchor is the focus, the running grid restarts, and auto-center resumes (a reset
     clears a suspension).
   - Through an empty, select or unplottable state with the SAME symbol on both sides (a resync
     passes through an empty frame), the anchor, the running grid and any suspension are kept.
   - A refining derived tick needs no reset: the anchor, a price of the old grid, is on the new one.
     The anchor is still SNAPPED onto the grid (`floor`) on every recenter, which changes nothing when
     it is already on it and repairs an anchor scrolled on a placeholder tick.
6. **Scrolling** moves the anchor (in the book state only; outside it, scrolling and "Center" do
   nothing):
   - The WHEEL is normalised: `deltaY` in pixels (`deltaMode` 0), lines (1, × the row height) or
     pages (2, × the rows shown × the row height) is ACCUMULATED, and the anchor moves one tick per
     row height accumulated, the remainder kept (a trackpad's stream of small events and its momentum
     scroll by distance, not by event count). Up for a negative `deltaY`. A `deltaY` of 0 (a
     horizontal swipe) does nothing and is not prevented (the macOS back-swipe still works). The listener is non-passive and calls `preventDefault`, so the
     panel or the page does not scroll too.
   - A wheel event with `ctrlKey` (Ctrl+wheel, a trackpad pinch) is left alone (no `preventDefault`),
     so browser zoom still works over the ladder.
   - ArrowUp / ArrowDown move one tick and PageUp / PageDown `max(1, n − 1)` ticks, with
     `preventDefault`.
   - Any scroll that moves the anchor SUSPENDS auto-center. The "Center" control (shown while
     suspended, or always when the option is off) moves the anchor to the focus and, if the option is
     on, resumes auto-center; it then moves focus to the ladder's root (`preventScroll`), since it
     hides itself. With the option off it stays, and keeps focus.

## Values and formatting

- **price**: grid prices at the running display scale (the larger of the tick's and the prices'
  scales): `100.05` for a 0.05 tick over two-decimal prices; a 0.25 tick over whole-number prices
  shows `7.25`, `7.00`.
- **sizes and volume** are formatted by the COLUMN's kind, which one column cannot mix (round 3: by
  the kind of SUM, a de-DE column showed 3,000 as `3.000` beside 3.3 as `3.3`), the same for one
  contributor or several, and as the order book shows the same values:
  - DECIMAL STRINGS: plain text at the sum's scale (as sent, for one contributor), exact. A string
    `exact()` refuses (over 64 characters) is shown as sent when alone and `—` when summed, so a
    string column never switches to a locale's convention;
  - NUMBERS: through `Intl.NumberFormat` in the viewer's locale; an exact sum of numbers (every one
    read by `exact()`, float64s through their shortest form, so `0.1 + 0.2` is `0.3`) is formatted
    from its exact decimal string (`format('3.3')` is `3,3` in de-DE) with no trailing zeros and at
    most the sum's scale in fraction digits, capped at 20 (the limit of an engine before
    NumberFormat v3; a float in [1e-6, 1) can reach a scale of 22), so integral and fractional values
    share one convention and a sum shows as the order book shows the same number;
  - a sum is exact when `exact()` reads every contributor, and numeric (`Number`) otherwise; a
    number `exact()` refuses (an exponent form) and a mix of strings and numbers in one cell (not
    one column kind) are numeric, through the order book's size format;
  - any non-finite value or sum (`Infinity`) is `—`; no contributor (zero, absent, or not a level) is
    an empty cell.
- Every value reaches the DOM through `textContent`.

## Layout and rendering

- **Layout.** The ROW HEIGHT is the density axis's `--sc-row-height` (`ctx.theme.token`: 22, 28 or
  34 px in the built-ins), else 20 px, and every row is held to exactly it (`height`, `line-height`,
  `overflow: hidden` on the cells), so the rows shown are exactly the rows visible. From the top: a
  BAR of fixed height (one line: the caption, ellipsised, never wrapping, and the "Center" control),
  then the HEADER row (one row height), then the ROWS. The rows' available height is the root's
  height minus the bar's and the header's fixed heights; the root is observed with a
  `ResizeObserver`, and a theme change (a density change alters `--sc-row-height` without resizing
  anything) re-reads the row height and re-derives the rows. The rows shown are
  `n = min(levels, floor(available / rowHeight))`, then made ODD by taking one fewer when even, and at
  least 1: a panel shorter than five rows shows fewer, never clipped rows (the band,
  `floor((n − 1) / 4)`, is then 0, so the anchor follows the focus every move). With no measurable
  height (a `clientHeight` of 0: hidden or unlaid-out), `n` = `levels`, made odd; a laid-out root too
  short for the bar and the header shows 1 row. The root has `overflow: hidden`, so the
  panel never scrolls natively.
- **Rendering.** Plain DOM: the root (`.sc-fin-dl`, `data-state` `book`, `select`, `empty` or
  `unplottable`) persists across states, so focus survives them. In the book state, a table of `n`
  rows created when `n` changes and UPDATED IN PLACE otherwise (text and attributes written only on
  change, as the order book's): header cells, and columns [volume] | bid | price | ask. The table is
  named by the bar's caption through `aria-labelledby`. The caption leads with the tick, so the
  ellipsis cuts the symbol, not the tick: "tick 0.01 (derived) · Depth ladder for SYM", "tick 0.05 ·
  Depth ladder for SYM", or with "(derived: tickSize is not a positive decimal)" for an invalid
  option. Each row
  carries `data-price`, and `data-best-bid`, `data-best-ask`, `data-last` when they apply. The last
  row's price cell is bold and outlined; the best bid's and best ask's size cells are shaded with the
  bid and ask colours. Both come from the stylesheet through those attributes (the side colours as
  custom properties on the root), never per-cell inline styles, so a moving marker is two attribute
  records.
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
  scroll at `n` = 101 makes at most 5 × 101 + 12 mutation records: four cells' text and each row's
  `data-price` (5n), plus the best-bid, best-ask and last markers and the two shadings moving off one
  row and onto another (at most 12); text and attribute records both counted. These COUNTS are pinned
  in the default suite. The
  issue also asks for smoothness against #224's frame budget (frames over 50 ms under 15%); #224 notes
  that budget is environment-sensitive, so the frame-sampling run is opt-in (`PERF=1`), drives a wheel
  storm at `levels` 101 in a viewport tall enough to show them (1280 × 3200: the harness's
  `density.normal` rows are 28 px, so 101 rows need about 2,830 px plus the bar and header; at the
  default 1280 × 720 `n` would be about 21), records `n` with the numbers, and the MR carries them with a same-machine
  baseline (the grid's `perf.spec.ts` on the same run). The simulator's default rate
  (50 ticks/s × 10 events) is above the dev harness's (20 × 5); the shell's 100 ms conflation caps
  the paints at 10/s either way.

## Click to trade (#299, ADR-0048)

**Declared intents** (`pack.json`, contract 2), each with params `symbol` (string), `price` (decimal)
and `quantity` (decimal):
- `buy`, "Buy at a price";
- `sell`, "Sell at a price".

The application maps either or both to its own command in the view's `commands` (ADR-0048 D2):

```json
"commands": {
  "buy":  { "command": "cmd.limitOrder", "bind": { "symbol": "intent.symbol", "price": "intent.price",
                                                   "qty": "intent.quantity", "side": "'BUY'" } },
  "sell": { "command": "cmd.limitOrder", "bind": { "symbol": "intent.symbol", "price": "intent.price",
                                                   "qty": "intent.quantity", "side": "'SELL'" } }
}
```

**Trading is on** when at least one of the two is available at mount (`ctx.commands.available`). With
trading off there is no quantity field, no status line, no `data-trade` cells and no click handling.
The hover PAUSE (below) applies either way: the owner asked for it whenever the cursor is over the
ladder.

A mount that later goes stale (the application changed the view, ADR-0048 D2) keeps its trading UI.
Its sends come back `not-sent`, "This panel's definition changed. Reload the panel.", in the status
line and as a notification. The panel's reload badge is already showing: the stale key and the badge
have the same causes (ADR-0048 D2's invariant).

| Option | Type | Default | Meaning |
|---|---|---|---|
| `quantity` | string | `"1"` | the quantity field's starting value: a positive plain decimal of at most 64 characters; anything else starts the field empty |

**The bar** holds, after the caption (which is ellipsised first):
- a "Paused" label, shown only while paused (below), with or without trading;
- with trading on:
  - a STATUS line (`.sc-fin-dl__status`);
  - a quantity field (`<input type="text" inputmode="decimal">`, `aria-label` "Order quantity",
    about 7 characters wide).

A disarmed ladder also shows it on the cells: trading cells dim and take a not-allowed cursor, so the
state is visible in a ladder too narrow for its status line.

The bar stays one line at its fixed 24 px height. The keyboard handler already acts only when the
event's target is the root, so typing in the field never scrolls the ladder.

**Where a click trades.**
- A row's BID cell sends `buy` at the row's price; its ASK cell sends `sell`. That holds at any price
  shown, with or without size there. A buy above the best ask is the application's to accept or
  refuse, as on any ladder.
- A cell of an available side carries `data-trade="buy"` or `"sell"`; the stylesheet gives it a
  pointer cursor and a hover outline. The volume and price cells never trade.

**A click sends only when all of these hold:**
1. The `click` is the primary button, with no modifier key (Ctrl-click is the context menu on macOS),
   and it is the first click of its sequence (`detail` exactly 1). A double click sends one order, not
   two. A click with no pointer behind it (`detail` 0: keyboard or assistive-technology activation,
   `el.click()`) is not a trading gesture and is ignored silently: there is no keyboard trading
   (ADR-0048, Consequences). An assistive-technology user reads the ladder; trading by it is the
   keyboard-trading follow-up.
2. The ladder is in the book state, and the clicked cell is a trading cell of an available side.
3. **The ladder was ARMED at the press AND at the release** (below), and the row did not change
   between them.
   - On `pointerdown` (primary, `isPrimary`) on a trading cell, the ladder records the cell, its
     row's painted price, the symbol, and whether the press fell inside the backstop's window (judged at
     the event's `timeStamp`, when the press HAPPENED, not when its handler ran: a stalled main thread
     must not let a press made just after a re-lay through, round 6).
   - On `pointerup` it records the RELEASE: the cell, its painted price, the symbol, and whether the
     ladder is armed. The gesture is judged as it stood at the release (round 6). A pointer that
     cannot hover (a touch) gets `pointerleave` AFTER `pointerup` and BEFORE `click` (Pointer Events),
     and the last pointer leaving re-arms; so a disarm during the hold survives the leave, and the
     leave does not
     discard the gesture.
   - The `click` must land on the same cell as the press and the release, with the same painted price and
     symbol.
   - The position check (below) runs at the press and at the release.
   - **The records belong to ONE gesture (round 7).** The ladder listens for `pointerdown`,
     `pointerup` and `click` on its ROOT, so any gesture anywhere in it starts, ends or consumes them.
     A release by another pointer (`pointerId`) is not this gesture's. A leave or `pointercancel` of
     the holding pointer before its release voids the press: a mouse that slips out mid-hold and back,
     re-arming the ladder, cannot complete a press made while disarmed. A touch's leave comes after its
     release, so it does not. Leaving the book state and hiding the panel clear both records.
4. The quantity field holds a positive plain decimal of at most 64 characters.

A refused click sends nothing and says why in the status line:
- "Prices moved: move off the ladder and back to trade" (disarmed, condition 3);
- "Prices moved, click again" (press and release differ, condition 3);
- "Enter a positive quantity" (condition 4).

Conditions 1 and 2 are silent: they are not a trading gesture.

**Sending.** `ctx.commands.send(side, { symbol, price, quantity })`:
- `price` is the row's painted `data-price` (the grid price at the book's scale, `priceLabel`), never a
  number;
- `quantity` is the field's text, trimmed;
- `symbol` is the book's symbol.

**The status line** shows the LATEST send, as text (never markup):
- "Buy 1 @ 101.25: sending";
- then one of "…: done", "…: refused: <message>", "…: outcome unknown: <message>" or
  "…: not sent: <message>".

The root's `data-outcome` attribute is `sending`, `done`, `refused`, `unknown` or `not-sent`.
- An older send that settles after a newer one does not overwrite the line.
- Every outcome but `done` is also a shell notification (ADR-0048 D3), so a refusal is never only in
  a status line the user may not be looking at.

**Re-centering pauses while the pointer is over the ladder.** Re-centering moves prices under a
pointer that has not moved, and a click then lands on a price the user did not aim at.
- `pointerenter` on the root sets PAUSED, with or without trading: the root's `data-paused` attribute, and the
  "Paused" label shows.
- While paused, AUTO-center never moves the anchor. The focus may leave the band, and the rows stay
  put.
- The user's own scrolling (wheel, keys) and "Center" still work: those move the prices because the
  user asked.
- Some changes re-lay the rows without the user, and they are not held back by the pause:
  - a first book (there was no ladder to keep);
  - a link change (a new instrument: the old anchor's prices are not near where it trades, so keeping
    them would show an empty ladder at meaningless prices);
  - a resize or density change, even one that keeps `n` and every price: a new row height or column
    width moves the cells under a still pointer;
  - a derived tick refining (it re-lays every price);
  - a span book returning to a ladder;
  - the rows moving on screen with no resize (chrome appearing above the ladder: a view toolbar strip,
    the panel header, a caption band). A move with no resize paints nothing, so the press re-checks
    the rows' position against the last paint's.

  The column set cannot change within a mount: `volumeColumn` is an option, and an option or `bind`
  change makes a pack view answer `needs-reload` and badges the panel; the mounted ladder keeps the
  options it read at mount (round 5).

  Each one, while PAUSED, DISARMS trading: `data-disarmed` on the root, and a click says "Prices
  moved: move off the ladder and back to trade" and sends nothing.
- The LAST pointer over the ladder leaving re-arms (the pause is per pointer, below). A pointer
  entering while another holds the ladder disarmed does not re-arm it.
- So the owner's rule holds in the form that matters, for a pointer the browser has reported
  (`pointerenter`). Auto-center never moves the anchor under it. Anything else that re-lays the rows
  under it, which cannot be held back, leaves the ladder unable to trade until the pointer has left.
  No cell changes under such a pointer and then trades. The one case the browser does not report is
  recorded below ("One known gap").
- **Detection compares paints, not causes.** Paints are coalesced: wheel, Center, data, resize and
  theme changes share one frame (`schedule` in `depth-ladder.ts`), so a frame has no single cause.
  - Each paint records what it LAID OUT: the state, the symbol, the grid (tick and origin), the
    anchor, `n`, the row height, the root's width, the column set, and the rows' position on screen
    (the top and left of their box). The width and the position are read at the END of the paint,
    after the rows are shown and drawn (round 6): read before, a table coming out of `display:none`
    records a zero box, and the next paint or press sees a move that never happened.
  - User input (wheel, keys, Center) records the USER ANCHOR: the anchor the user's last action since
    the previous paint put in place. The paint compares against it and then clears it.
  - While PAUSED, a paint DISARMS unless every laid-out field equals the previous paint's, except the
    anchor. The anchor must equal the user anchor, or the previous anchor when the user did
    nothing.
  - This is order-independent. A user scroll and a link change in one frame disarm, whichever came
    first, because the symbol differs. A user scroll alone does not.
  - Data changes that move no row (sizes, the last mark, best bid and ask) are not layout, and
    they never disarm.
- The test drives each cause alone, and a user scroll combined with each system cause in both
  orders within one frame.
- PAUSED is per POINTER (round 7): the ladder keeps the ids of the pointers over it (added on
  `pointerenter`, removed on `pointerleave` and `pointercancel`, cleared when hidden), and is paused
  while any is. A finger tapping the quantity field and leaving does not unpause under a mouse that
  still rests there. The LAST pointer leaving, and the panel being hidden (`visibility` false), clear
  PAUSED and re-arm. Dispose removes the ladder.
- Clearing PAUSED schedules a paint, which re-centers at once if the focus left the band meanwhile.
  While hidden no paint runs, so a hidden ladder re-centers when it is shown again.

**One known gap, recorded (design round 8): a panel shown again under a still mouse.**
- The ladder knows a pointer is over it only when the browser reports one (`pointerenter`).
- Hiding the panel clears that record. A dockview keep-alive panel is hidden with `visibility:hidden;
  pointer-events:none`, and the browser delivers the leave.
- If the panel is then shown again with the mouse unmoved, which only keyboard-driven panel switching
  does, nothing re-reports the pointer until the ladder next lays out.
- Until then the ladder is unpaused, so ONE market move can re-center it under the still cursor.
  Measured in Chromium and WebKit: one re-center, then `pointerenter` arrives and later moves are held.
- The bound:
  - the backstop refuses a press within 500 ms of that re-center, and of the show itself;
  - only a press after that, on the moved cell, without the mouse having moved, trades a cell that
    moved under it;
  - a mouse tab switch moves the pointer through the tab strip, which the browser reports normally.
- **Accepted for now.** The alternative keeps the pointer record across a hide and ignores leaves
  delivered while hidden. Its cost is a "Paused" that sticks after a pointer moved away while the
  panel was hidden, until the pointer passes over the ladder again. That trade-off is the owner's to
  revisit.

- **The backstop (round 5).** The pause protects a pointer already over the ladder, and nothing before
  it got there.
  - A touch has no hover: `pointerenter` comes WITH the tap, so a re-center in the moment before the
    tap is not held back.
  - A fast entry, and an overlay lifting off a resting pointer, are the mouse's versions.
  - So every paint that re-laid the rows without the user starts a clock, paused or not. The first
    paint counts too, and so does the panel being shown again: the rows just appeared.
  - A press within `RELAY_GUARD_MS` (500 ms) of it is refused with "Prices moved, click again".
  - The window is a deliberate trade-off: longer than the time it takes a person to see a price and
    press, short enough not to block deliberate trading.
  - The pause and the disarm remain the exact rule after entry; the backstop covers only the window
    before it.
- **A click trades only what was painted.** The symbol and the price come from the last paint (the
  ladder's own record and the row's `data-price`), never from `data.rows()`. The feed notifies a frame
  or more before the ladder paints, so a link change delivered but not yet drawn sends nothing new: the
  click sends the painted symbol at the painted price, which is what the user aimed at.

The pause is a model input (`recenter(…, paused)`), so its cases are pure tests. The DOM tests prove
only the wiring.


## Tests

- `exact.test.ts`: reading (plain decimals, float64s, exponent forms refused, 64 and 65 characters),
  compare, add, the floor toward −∞ for negatives, ticks between, toText, a canonical key.
- `ladder-model.test.ts`:
  - the running derived grid: a GCD that only refines, including non-contiguous rows (`100.06`,
    `100.03`, `100.01`: every size on its own price), one row, duplicates of one price, the deepest ask
    moving (the anchor and grid kept), a levels-only book that gains and loses a finer price (the tick
    stays refined), a link change (restarts: two symbols with different spacings, 0.01 then 0.05), a one-price
    first book then a 0.05-spaced book (the placeholder never seeds the GCD: tick 0.05, and an anchor
    scrolled earlier snaps onto the grid), and a float `p += 0.01` feed (unplottable, set tickSize);
  - a given tick that does not divide the prices (sizes, volumes, best and last merged, exactly), and
    a negative price it does not divide;
  - sums and formatting by the column's kind: only `hasSize` values; decimal strings as plain text;
    numbers through `Intl` (exact sums from their decimal string, so `0.1 + 0.2` is `0.3`), checked in
    de-DE with 3000 and 3.3 in one column (`3.000` and `3,3`); a decimal string over 64 characters
    shown as sent alone and `—` summed; an exact string format beyond a double's digits; `—` for any
    non-finite value;
  - best bid and ask; the last row, with two marked rows (the higher) and none (the mid);
  - the focus, including a negative one-tick-spread mid;
  - the rows shown (always odd; an even `levels` shows one fewer); the band at `b` and `b + 1` on both
    sides for `n` = 7 and 25 (and `n` = 5 at a MEASURED height in the panel test, with Page and the wheel
    at the measured `n` and the token's row height); first book, link change (restarts and resumes), resync through empty, select or unplottable (keeps);
  - wheel normalisation (a pixel stream accumulates, a line-mode notch, `deltaY` 0 ignored, `ctrlKey`
    left alone), arrows and pages, suspension, Center;
  - unplottable books (an exponent-form price, 65 characters, a missing price on a gap row, an
    implausible span).
- `depth-ladder.test.ts`:
  - the four states with literal texts and `data-state` values, the message shown and hidden with
    `display`; the SUBSCRIPTION's total at the call site (a whole-looking one-symbol book with a larger
    total is "Select an instrument"; `bookState(rows, rows.length)` turns it red);
  - the rows shown, the price column at the tick, the bid, ask, volume and last cells, best and last
    attributes, the volume column only when bound and on; formatting;
  - layout: the row height from `--sc-row-height`; `n` from the root's height less the bar and the
    header (odd, at least 1, capped by `levels`), re-derived on resize and on a theme change (a
    density change); Page keys move `max(1, n − 1)`;
  - updated in place: a paint with unchanged data makes no DOM mutation but the host paint counter;
    one changed size makes exactly one text mutation; several changes in a frame make one paint; a
    one-tick scroll at 101 rows makes at most 5 × 101 + 12 records;
  - wheel, keys (with `preventDefault`) and Center (focus moves to the root); nothing outside the
    book state; an event after dispose queues nothing;
  - colours (including a hostile colour setting falling back), option guards (`tickSize` at 64 and 65
    characters, invalid → derived with the caption note), hidden and theme lifecycle, a throwing paint
    reported once, dispose (frame, listeners, observer);
  - click to trade (#299): a bid click sends `buy` and an ask click `sell` with the row's exact price,
    the symbol and the trimmed quantity; nothing is sent for the volume or price cell, a secondary
    button, a modifier, a second click of a double click, an unavailable side, a non-book state, an
    invalid quantity (the status says so), a press and release on different cells or prices ("Prices
    moved, click again"), or a disarmed ladder: each of a link change, a first book, a resize that
    alters `n`, a same-`n` density change, a width-only resize, a span book returning and the rows
    moving on screen (checked at the press), while paused, disarms; each combined with a user scroll
    in one frame, in both orders, disarms; pointerleave re-arms; a user scroll or Center alone under
    the pointer does not disarm, nor does a size change; the backstop refuses a press within its
    window of the first paint and of a link change, unpaused; a link change delivered but not painted
    sends the PAINTED symbol and price; the
    status line through every outcome, as text, a late older outcome not overwriting a newer one; no
    quantity field, status line or `data-trade` with trading off; a stale mount's click reports the
    reload message;
  - a touch tap in the real event order (enter, down, up, LEAVE, click) trades; one within the
    backstop's window is refused; a re-lay during the hold is refused though the leave re-arms; the
    first press over a quiet book that came out of `display:none` is armed (geometry read after
    layout); the backstop judges a press by its `timeStamp`; a panel shown again starts the backstop;
  - the pause, with trading on AND off: pointerenter sets `data-paused`, and a focus leaving the band does not move the anchor
    (the same frame without the pause does); wheel, keys and Center still move it; pointerleave clears it and re-centers at
    once; hidden clears it (it re-centers when shown); a focus leaving the band while paused leaves the anchor;
  - only the ladder gets `commands`: the narrowed context plus `commands` in its sole mount call, and
    the module-graph scan
    adapted to a panel with DOM handlers (it keeps the `selection` and indirect-`ctx` bans, allows
    `addEventListener` on the panel's own nodes, and bans `window`, `document` and `globalThis` as a
    listener's receiver);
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
- The existing spec first moves the mouse to the page's corner, away from the ladder, since the pause
  now applies to every ladder and opening the panel can leave the pointer over it.
- `e2e/depth-ladder-trade.spec.ts` (#299), on a panel mapping `buy` and `sell` to the harness's
  `cmd.limitOrder`:
  - a click on a bid cell reports "done" with that row's price;
  - with the pointer resting over the rows for 8 s, the anchor (the middle row's `data-price`) takes
    ONE value, while the unpaused spec above sees at least two in the same time (its mutation, "never
    pause", turns this red);
  - after the pointer leaves, the anchor moves again within the unpaused spec's window.
  - on a touch screen (`hasTouch`), a `tap()` on a bid cell trades: Chromium's real touch order,
    leave before click (round 6), with auto-center off so nothing re-lays before the tap;
- round 7's gesture records: a press made while disarmed never trades across a mid-hold leave and
  return or a hide and show; a cancel voids the press; another pointer's release is not the gesture's;
  a press outside the rows resets the records, and a click elsewhere in the ladder consumes them;
  another pointer's leave re-arming mid-hold does not let a disarmed press trade; `detail` 0 is silent; leaving the book state clears a
  pending gesture; a finger leaving does not unpause under a resting mouse;
- `pack.test.ts` proves that only the ladder's mount receives `commands`: every other finance mount
  gets a context without the key (ADR-0048 D4).
