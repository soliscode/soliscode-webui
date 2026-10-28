# Panel pack type: `finance.time-and-sales`

**Phase:** first public release (#297, ADR-0045 D9). **Pack:** `finance` (`client/packs/finance`,
installed into `webui.packs.dir` like any pack, ADR-0046). It reads the simulator's `trades` table
(#294) or any table of the same shape.

## What it shows

A trade tape, newest first: one row per trade with its time, price, size, (when bound) aggressor side
and (by option) symbol. Each trade's price is coloured by its TICK: up if it traded above the previous trade
of the same instrument, down if below, and, on an equal price, the direction of the last move (the
standard "zero-plus / zero-minus tick"). A trade at or above an optional size threshold is
highlighted. The tape is read-only: nothing is selected, and it sends nothing, BY CONSTRUCTION: the
mount receives the pack's shared narrowed context (`read-only-context.ts`, moved out of the depth
chart, #296), which has no `selection` and only `get`/`watch` of the settings, and a test pins its keys
and the sole mount call (Codex design round 1). Since #297 that context also carries `bound` (a pure
lookup of the view's bindings, bound to the shell's context): the tape needs it to tell an UNBOUND
`side` slot (no column) from a bound one whose values are absent (a column of empty cells), and it can
neither select nor send. The depth chart's exact-key test lists it.

The view type is named `time-and-sales`, not `timeAndSales` as the issue wrote it: SDK view-type
names match `[a-z][a-z0-9-]*` (as `order-book` and `depth-chart` before it).

## Metadata

```json
"view": {
  "type": "finance.time-and-sales",
  "table": "trades",
  "bind": { "sequence": "tradeId", "time": "time", "price": "price", "size": "size",
            "side": "side", "symbol": "symbol" },
  "config": { "rows": 50, "largeSize": 0, "symbolColumn": true },
  "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "resubscribe",
                               "fields": { "symbol": "id.ticker" } } ] }
}
```

Declared data: `{ "mode": "rows", "window": 200, "sort": { "slot": "sequence", "dir": "desc" } }`.

- **Sort by `sequence`, not `time`.** The issue first said `time desc`; the #294 data contract (doc
  `server-apps-and-plugins.md`, "Order-book and trade tables") gives the true order: `tradeId` is a
  plugin-wide sequence increasing across every symbol, while `time` can tie (several trades in one
  tick) and `seq` restarts per symbol. So the slot the tape sorts by is `sequence`, bound to
  `tradeId`, and it is REQUIRED: the order the panel draws is the order the window delivers.
- **Window 200.** The tape shows at most 200 rows (the `rows` option, below). Linked to a symbol,
  that is the newest 200 of its `tradeHistory` (50 by default, 1,000 at most); unlinked, the newest
  200 of the mixed tape. The #294 caveat applies to the unlinked tape: each symbol keeps only its last
  `tradeHistory` trades, so a deep window can show a quiet symbol's older trades where a busy
  symbol's were evicted. A tape is not a book: there is no "whole subscription" rule, and a partial
  window is exactly what a tape shows.

| Slot | Column types | Required | Meaning |
|---|---|---|---|
| `sequence` | `int64` | yes | the trade's position in the true order (the simulator's `tradeId`); the sort key |
| `time` | `timestamp` | yes | when it traded. Only `timestamp`: the contract delivers it in epoch microseconds (`SlotRow.time`), and an `int64` column would leave the unit a guess |
| `price` | `decimal`, `float64` | yes | the trade price, shown as sent (a decimal keeps its scale) |
| `size` | `int64`, `float64`, `decimal` | yes | the traded size |
| `side` | `string` | no | the aggressor (`BUY` / `SELL`); a column is shown when bound |
| `symbol` | `string` | yes | the instrument. REQUIRED: the tick compares a trade with the previous trade of the SAME instrument, and an unlinked tape mixes instruments, so without it one instrument's price would be compared with another's (Codex design round 1) |

| Option | Type | Default | Meaning |
|---|---|---|---|
| `rows` | integer 1..200 | 50 | rows shown, newest first |
| `largeSize` | integer 0..9007199254740991 | 0 | highlight a trade whose size is at or above this; 0 turns it off. An INTEGER, so it converts exactly (`BigInt(n).toString()`, never an exponent): a `number` option would render `1e21` or `1e-7` with an exponent, and a JSON number above 2^53 loses its authored digits |
| `symbolColumn` | boolean | true | show the symbol column (useful unlinked; redundant linked) |

| Setting | Type | Scopes | Default |
|---|---|---|---|
| `finance.timeAndSales.upColor` | color | global, app, panel | the theme's `--sc-chart-up`, then `--sc-up`, then `#1ea672` |
| `finance.timeAndSales.downColor` | color | global, app, panel | the theme's `--sc-chart-down`, then `--sc-down`, then `#dc2626` |

Colours resolve through the pack's shared `sideColors` (up = bid side, down = ask side), with the
CSS check (`cssColor`): the tape paints with the CSSOM (`style.color`), which assigns one property and
cannot carry a declaration, as the order book does. Options are read through guards (`rows` an
integer clamped to 1..200, else 50; `largeSize` a safe integer ≥ 0, else 0; `symbolColumn` a boolean,
else true).

## Values and formatting (#182)

Column `format` (#182) is not yet applied by the shell, so a pack formats from the column TYPES, as the
order book does:

- **time**: `HH:MM:SS.mmm` in the viewer's local time zone. The raw value is epoch MICROSECONDS; the
  panel floors it to milliseconds (`Math.floor(micros / 1000)`, the rule the shell's own formatter uses
  in `value-format.ts`, so `-1` µs is the millisecond before the epoch, not after), rather than
  `SlotRow.time`, which lets `Date` truncate toward zero. A missing or non-finite value, or one outside
  the `Date` range (`int64` max is), is a blank cell.
- **price**: a decimal string as sent (exact, its scale kept); a `float64` through `String(n)`.
- **size**: a decimal string as sent; a number through `Intl.NumberFormat` with up to 20 fraction
  digits, and scientific notation below 1e-6, as the order book's sizes (#295).
- **side**: the text as sent, uppercase or not; **symbol**: as sent.

Every value reaches the DOM through `textContent`, never markup.

## The tick (`tape-model.ts`, pure)

From the rows (newest first, as delivered), the model walks OLDEST to newest, keeping, per symbol (a
required slot), the previous trade's price and the last direction:

- a row whose `symbol` is missing or not a string is **neutral** and joins NO chain: a required slot
  binds a column, not a value in every row, and grouping such rows would compare one instrument's
  price with another's (Codex design round 2);
- the first trade of a symbol in the window has no previous trade: **neutral** (no colour);
- a price above the previous: **up**; below: **down**;
- an equal price: the **last direction** (neutral if there has been no move yet).

Prices are compared EXACTLY within a stated domain: two decimal strings by their digits (the order
book's `decimalDiff` sign, BigInt scaled), a float64 numerically. A price that cannot be compared
breaks the chain (that trade is neutral and the next starts afresh): a non-plain decimal, a decimal
LONGER THAN 64 characters (`MAX_PRICE_LENGTH`, the order book's bound: BigInt parsing grows faster
than linear, so a longer string is never parsed), a non-finite number, a decimal against a float, or
a missing price. Tested at 64 characters and at 65. The tick of the oldest rows in the window depends on the window (the trade
before them is not in it), which is inherent to a windowed tape.

**Large trades**: `size ≥ largeSize` (when `largeSize > 0`). A number size compares numerically; a
decimal size compares by digits against `BigInt(largeSize).toString()`, so it is exact for every
threshold the option allows (a safe integer). A decimal size longer than 64 characters is never
highlighted (the same bound). Tested at 2^53 − 1 and with a size just below and at the threshold.

## Rendering

- Plain DOM, updated in place: one table, one `<tr>` per row KEY (`symbol#slot` from the simulator,
  opaque here), reused across paints and moved only when the order changes. The simulator's ring
  overwrites a slot with a new trade, so a reused row's cells are rewritten when their text changes
  (text and attributes written only on change, as the order book's).
- A paint is one `requestAnimationFrame` after a data, setting or theme change, and only while
  visible; a hidden panel paints when shown. A paint that throws is reported once
  (`ctx.reportProblem`) and painting stops. Dispose removes the DOM and every listener.
- States (`data-state` on the root): `tape` (rows to show), and `empty` with "No trades to show" when
  the subscription has no rows (linked to a symbol with no trades, or nothing traded yet).
- The tick sets each price cell's colour (`style.color`) and a `data-tick` of `up`, `down` or
  `neutral`; a large trade's row gets `data-large` and bold text.
- No `aria-live`: a tape announcing every trade would drown a screen reader. The table has a caption
  ("Time and sales") and header cells.

## Tests

- `tape-model.test.ts`: the tick across up, down and equal prices (the last direction kept, the issue's
  acceptance), per symbol on a mixed tape, the first trade neutral, exact decimal comparison (`100.10`
  vs `100.1` equal; digits beyond a double), a broken chain (including a 65-character price, with 64
  still compared), a chain starting afresh after a break (the last direction too), a row with no
  symbol (neutral, in no chain), and large-trade detection for decimals
  and numbers at the threshold, at 2^53 − 1, and for decimal sizes of 64 characters (compared) and 65
  (never large).
- `time-and-sales.test.ts`:
  - rows newest first and capped by `rows`, with the tick computed over the WHOLE window before the
    cap (the oldest shown row ticks against an unshown older trade);
  - the side column only when bound (and shown, with empty cells, when bound but absent in every
    row), the symbol column by option; formatting, including a time of
    `int64` max (blank) and `-1` µs (floored);
  - rows reused by key: a new trade at the top keeps the other rows' nodes; a paint with unchanged
    data makes no DOM mutation at all (a `MutationObserver`); a ring slot overwritten with a new trade
    moves its node and rewrites every cell, clearing a stale tick, colour and `data-large`;
  - each row carries `data-sequence`, so the browser spec can check the order;
  - the empty state; colours from settings, tokens and fallback; option guards; hidden and theme
    lifecycle; a throwing paint reported once and never painted again; dispose;
  - read-only by construction: the narrowed context's keys and the sole mount call, plus the depth
    chart's module-graph scan over the tape's whole local import graph (checked complete: no
    `selection` in code, no handler registration, no computed/spread/cast access to `ctx`);
  - rows leaving the window or the `rows` cap leave the DOM; tape to empty hides the table and back;
    a ring overwrite rewrites the time and size cells; a down-colour setting change repaints;
  - the viewer's local time zone, checked under a fixed zone (`Asia/Kolkata`; the pack's tests run in
    the forks pool, where a runtime `TZ` change takes effect).
- `pack.test.ts`: the kit's cases for `finance.time-and-sales`, and the COMPLETE parsed declaration
  as one exact literal (data, every slot's types and required flag, every option's type, default and
  bounds, every setting's id and scopes): the shell applies the data declaration and the kit derives
  its expectations from the declaration, so this is the only test that sees a change to it (Codex
  design rounds 1 and 2).
- `e2e/time-and-sales.spec.ts`: the panel declared from metadata alone on the dev harness's `trades`
  table (the `book-sim` source's second projection) shows trades with a formatted time, price and
  size; the rows' `data-sequence` values strictly decrease top to bottom (the `tradeId` order, whatever
  the times), read in one evaluate; and a later read has a HIGHER top sequence, so new trades arrive
  at the top. That an existing row's node moves down rather than being redrawn is pinned by the unit
  test (the live cadence is not controlled in e2e). With the declared sort flipped to `asc`, the spec
  fails.
- Also pinned: hostile `symbol`, `side`, `price` and `size` values (markup) reach the page as literal
  text and create no element; the tape carries no `aria-live`.
