# Core view type: `kpi` (the KPI or stat tile)

**Phase:** first public release (#278, doc 16 G1/G4). **Type:** core, declared on the panel contract
([ADR-0052](../decisions/adr-0052-declared-core-view-types.md)): it is written on
`@soliscode/panel-sdk`'s `PanelContext` only, under `app-shell/src/core-panels/`, and an application
uses it from metadata alone. **metadataVersion:** 1.32.

## What it shows

One number, large: the latest value of one column. Below it, optionally:

- its **change** against a reference column of the same row (absolute, percent, or both), with a sign
  and an arrow, coloured by whether the move is good;
- a **trend line** (a sparkline) of the value's recent history, from a history table.

The tile is read-only and keeps no state of its own: every paint is a function of the window and the
options. It selects nothing, emits no link context and sends no command.

## Metadata

```json
"view": {
  "type": "kpi",
  "table": "account-summary",
  "bind": { "value": "equity", "reference": "openingEquity" },
  "config": { "label": "Equity", "prefix": "$", "decimals": 2, "change": "both" }
}
```

```json
"view": {
  "type": "kpi",
  "table": "cpu-history",
  "bind": { "value": "cpuPercent", "time": "sampledAt" },
  "config": { "suffix": "%", "decimals": 1, "change": "none", "goodDirection": "down", "trendPoints": 120 }
}
```

The declaration (`since: "1.32"`; both runtime copies are pinned to
`metadata/vectors/view-types/core-view-types.json`, ADR-0052 D2):

```json
{
  "name": "kpi",
  "title": "KPI",
  "data": { "mode": "rows", "window": 240, "sort": { "slot": "time", "dir": "desc" } },
  "slots": {
    "value":     { "types": ["int64", "float64", "decimal"], "required": true },
    "reference": { "types": ["int64", "float64", "decimal"], "required": false },
    "time":      { "types": ["timestamp", "int64"], "required": false }
  },
  "options": [
    { "id": "label",         "type": "string", "title": "Caption above the value" },
    { "id": "prefix",        "type": "string", "default": "", "title": "Text before the value" },
    { "id": "suffix",        "type": "string", "default": "", "title": "Text after the value" },
    { "id": "decimals",      "type": "integer", "minimum": 0, "maximum": 10, "title": "Fraction digits" },
    { "id": "change",        "type": "enum", "values": ["percent", "absolute", "both", "none"], "default": "percent", "title": "Change against the reference" },
    { "id": "goodDirection", "type": "enum", "values": ["up", "down", "none"], "default": "up", "title": "Which move is good" },
    { "id": "trend",         "type": "boolean", "default": true, "title": "Draw the trend line (needs time bound)" },
    { "id": "trendPoints",   "type": "integer", "default": 60, "minimum": 2, "maximum": 240, "title": "Rows in the trend line" }
  ]
}
```

**Publish** applies the pack-view rules to it (ADR-0045 D6 §2, ADR-0052 D3):
- `table` is required, and `value` must be bound;
- a bound column must exist, with an accepted type;
- a `config` key must be an option, with a valid value.

It also refuses:
- `commands`, a `highlight` consume, `onUnlink: "keep"` and any `linking.emits` rule;
- any `settingDefaults` (the type consumes no setting);
- the type itself below 1.32, with one error.

A `resubscribe` consume works as it does for a pack view; `params` are refused, as for any pack view (ADR-0045 D5).

## Behaviour

**T1. Which row.** The tile shows the window's first row.
- With `time` bound, the window is the table's rows sorted by `time`, newest first, so the tile shows
  the **latest** row of a history table.
- With `time` unbound the subscription carries no sort, and the first row is the first of the
  server's unsorted window. Bind a table with one row (an aggregate, a summary, one scoped instrument),
  or bind `time`.

**T2. The value.** The bound `value` of that row, formatted by T6, between `prefix` and `suffix`.
- No row: the tile shows *No value*.
- A row whose value is absent or not displayable (T6): the tile shows an em dash, and the change line
  is hidden.

**T3. The change** (`change` ≠ `none`, and `reference` bound and finite in the same row):
- absolute: `value − reference`, formatted by T6's change rule;
- percent: `(value − reference) / |reference| × 100`, rounded to two fraction digits. A zero reference
  has no percent: `percent` then shows nothing, and `both` shows the absolute only. A difference or a
  percent that is not finite (an overflow, a subnormal reference) is not shown either;
- **the direction is decided after rounding**: a change that rounds to zero (in every part shown) is
  zero. A zero change shows `0` (or `0.00%`), no arrow, and the neutral colour. Otherwise the sign is
  Intl's (`signDisplay: "exceptZero"`, so the locale's own minus) and the arrow is ▲ or ▼.

The arithmetic is in double precision. It is for display, as the SDK's `num()` is: a decimal's own
value (T2) is formatted exactly, its difference is not.

**T4. Good and bad.** `goodDirection: up` paints a rise in `--sc-color-success` and a fall in
`--sc-color-error`; `down` the reverse; `none` paints both in `--sc-color-text-secondary`, as is a zero
change. A token value is used only if the browser parses it as a colour (`CSS.supports('color', …)`),
and is assigned through the CSSOM (`style.color`), never written into markup. A value that fails, or an
empty token, leaves the change in the tile's inherited text colour. Colour is never the only cue: the
sign and the arrow carry the direction (themes.md, WCAG 1.4.1).

**T5. The trend** (`trend: true` and `time` bound). A line through the newest `trendPoints` rows of the
window with a displayable value, oldest at the left, in `time` order and evenly spaced, scaled to their
own minimum and maximum (a flat run is a level line through the middle). Fewer than two values draw
nothing. Its stroke is `--sc-color-primary` under T4's rule, else `currentColor`.

The panel keeps no history: the trend is the window, so a re-scope (a linking `resubscribe`) replaces it with the new scope's rows, and a remount draws it at once. **With `time`
unbound there is no trend**, whatever `trend` says: a rows panel has no history but the window, and
the contract gives it no re-scope signal, so a history the panel kept could join two scopes into one
line. (A tile over a one-row table that wants a trend binds a history table instead.)

**T6. Number format.** The viewer's locale, with grouping (`Intl.NumberFormat`).
- **`decimals` set**: exactly that many fraction digits, for the value and the absolute change.
- **`decimals` unset**:
  - a `decimal` value in plain form (`-?digits[.digits]`, at most `MAX_DECIMAL_LENGTH` characters, the
    SDK's 64) is formatted from its string, so it is exact, with its own fraction digits, capped at 20
    (rounded half-expand beyond);
  - a `decimal` in any other form, or longer, is formatted from `num()` by the `float64` rule;
  - an `int64` has no fraction digits;
  - a `float64` shows up to 6.
- **The absolute change, `decimals` unset**: the value's displayed fraction digits, capped at 6.
- A value `num()` cannot make finite (NaN, ±Infinity, absent) is not displayable (T2).

**T7. Label.** `label` is shown above the value. Without it, the tile shows no caption of its own (the
panel's title is the caption). The tile's accessible name is `label`, else the region's label
(`ctx.regionLabel`). The sparkline is decorative (`aria-hidden`); the value and the change are text.

**T8. Text only.** `label`, `prefix` and `suffix` are written as text (`textContent`), never as markup.

**T9. Size.** The value's type scales with the tile (a CSS container query), from a 16px floor. The
change line and the trend scale with it. Long text is cut with an ellipsis, never wrapped over the
sparkline.

**T10. Visibility and theme.** While the panel is hidden the tile does not paint. It repaints once on
being shown, and on a theme change (`ctx.theme.onChange`).

**T11. Problems and disposal.** An unbound or mistyped slot at runtime is the shell's problem state
(ADR-0045 D8), as for any declared type. A paint that throws reports one problem
(`ctx.reportProblem`) and the tile stops painting. `dispose` removes every listener and the tile's DOM.

## Tests

- **Unit, the model** (`core-panels/kpi-model.ts`, pure): T1 row choice; T2 no row, absent, non-finite;
  T3 each `change` mode, a zero reference, rounding to zero (`0.0004` at `decimals: 2` is `0`, no arrow,
  neutral), sign by locale; T5 fewer than two points, a flat run, non-finite points skipped, the
  `trendPoints` cap, no trend with `time` unbound; T6 each type, the 20-digit cap and its rounding, a
  64- and a 65-character decimal, an exponent-form decimal (`1.5e-300`), negative zero.
- **Unit, the mount** (fake `PanelContext`): T4 a colour token that `CSS.supports` refuses, and an
  empty one; T7 accessible name with and without `label`; T8 a `label` of `<img src=x onerror=…>`
  lands as text; T10 no paint while hidden and one paint on show, a repaint on theme change; T11 a
  throwing paint reports once, and dispose removes listeners.
- **Shared vectors**: `packs/views.json` (`kpi` at 1.21, 1.31 and 1.32; every refusal listed under
  *Publish*), `link-unlink/cases.json` (`keep` refused on `kpi`), `packs/declarations.json` (`kpi` is
  a reserved pack id), `view-types/core-view-types.json` (both copies).
- **The pack view**: `subscribeSpec` leaves `sort` out when the sort slot is unbound.
- **e2e**: the demo-system application gains a KPI panel over a history table, and a spec reads the
  rendered value, change and the trend's presence.

## Not in this release

- A trend for a time-unbound tile (it needs a re-scope signal in the contract, or backfill).
- A time-scaled sparkline that shows gaps (the trend is evenly spaced, T5).
- A threshold colour (a value above or below a bound).
- Settings (a colour override), selection and emits, `onUnlink: "keep"` (ADR-0052 D1, D3).
