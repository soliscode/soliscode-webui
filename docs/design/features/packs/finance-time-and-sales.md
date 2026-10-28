# Panel pack type: `finance.time-and-sales`

**Phase:** first public release (#297, ADR-0045 D9). **Pack:** `finance` (`client/packs/finance`,
installed into `webui.packs.dir` like any pack, ADR-0046). It reads the simulator's `trades` table
(#294) or any table of the same shape.

## What it shows

A trade tape, newest first: one row per trade with its time, price, size and (when bound) aggressor
side and symbol. Each trade's price is coloured by its TICK: up if it traded above the previous trade
of the same instrument, down if below, and, on an equal price, the direction of the last move (the
standard "zero-plus / zero-minus tick"). A trade at or above an optional size threshold is
highlighted. The tape is read-only: nothing is selected, and it sends nothing.

The view type is named `time-and-sales`, not `timeAndSales` as the issue wrote it: SDK view-type
names match `[a-z][a-z0-9-]*` (as `order-book` and `depth-chart` before it).

## Metadata

```json
"view": {
  "type": "finance.time-and-sales",
  "table": "trades",
  "bind": { "sequence": "tradeId", "time": "time", "price": "price", "size": "size",
            "side": "side", "symbol": "symbol" },
  "config": { "rows": 50, "largeSize": 0 },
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
| `symbol` | `string` | no | the instrument; a column is shown when bound (useful unlinked), and the tick is computed per symbol either way |

| Option | Type | Default | Meaning |
|---|---|---|---|
| `rows` | integer 1..200 | 50 | rows shown, newest first |
| `largeSize` | number ≥ 0 | 0 | highlight a trade whose size is at or above this; 0 turns it off |

| Setting | Type | Scopes | Default |
|---|---|---|---|
| `finance.timeAndSales.upColor` | color | global, app, panel | the theme's `--sc-chart-up`, then `--sc-up`, then `#1ea672` |
| `finance.timeAndSales.downColor` | color | global, app, panel | the theme's `--sc-chart-down`, then `--sc-down`, then `#dc2626` |

Colours resolve through the pack's shared `sideColors` (up = bid side, down = ask side), with the
CSS check (`cssColor`): the tape paints with the CSSOM (`style.color`), which assigns one property and
cannot carry a declaration, as the order book does. Options are read through guards (`rows` an
integer clamped to 1..200, else 50; `largeSize` a finite number ≥ 0, else 0).

## Values and formatting (#182)

Column `format` (#182) is not yet applied by the shell, so a pack formats from the column TYPES, as the
order book does:

- **time**: `HH:MM:SS.mmm` in the viewer's local time zone, from `SlotRow.time` (epoch microseconds
  to a `Date`); a missing or non-finite time is a blank cell.
- **price**: a decimal string as sent (exact, its scale kept); a `float64` through `String(n)`.
- **size**: a decimal string as sent; a number through `Intl.NumberFormat` with up to 20 fraction
  digits, and scientific notation below 1e-6, as the order book's sizes (#295).
- **side**: the text as sent, uppercase or not; **symbol**: as sent.

Every value reaches the DOM through `textContent`, never markup.

## The tick (`tape-model.ts`, pure)

From the rows (newest first, as delivered), the model walks OLDEST to newest, keeping, per symbol (or
one group when `symbol` is not bound), the previous trade's price and the last direction:

- the first trade of a symbol in the window has no previous trade: **neutral** (no colour);
- a price above the previous: **up**; below: **down**;
- an equal price: the **last direction** (neutral if there has been no move yet).

Prices are compared EXACTLY: two decimal strings by their digits (the order book's `decimalDiff`
sign, BigInt scaled), a float64 numerically. A price that cannot be compared (a non-plain decimal,
a non-finite number, or a decimal against a float) breaks the chain: that trade is neutral and the
next starts afresh. The tick of the oldest rows in the window depends on the window (the trade
before them is not in it), which is inherent to a windowed tape.

**Large trades**: `size ≥ largeSize` (when `largeSize > 0`), compared exactly for a decimal size
(the threshold as a plain decimal string, the same digit comparison) and numerically for a number.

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
  vs `100.1` equal; long decimals), a broken chain, and large-trade detection for decimals and numbers.
- `time-and-sales.test.ts`: rows newest first and capped by `rows`; the optional columns appearing
  only when bound; formatting; rows reused by key across paints (a new trade inserted at the top keeps
  the other rows' nodes); a ring slot overwritten in place; the empty state; colours from settings,
  tokens and fallback; option guards; hidden and theme lifecycle; dispose.
- The pack kit (`pack.test.ts`): the kit's cases for `finance.time-and-sales`.
- `e2e/time-and-sales.spec.ts`: the panel declared from metadata alone on the dev harness's `trades`
  table (the `book-sim` source's second projection) shows trades, and NEW trades appear at the top: a
  later top row is a different key, and the earlier top row has moved down.
