# Core view type: `kpi` (the KPI or stat tile)

**Phase:** first public release (#278, doc 16 G1/G4). **Type:** core, declared on the panel contract
([ADR-0052](../decisions/adr-0052-declared-core-view-types.md)): it is written on
`@soliscode/panel-sdk`'s `PanelContext` only, under `app-shell/src/core-panels/`, and an application
uses it from metadata alone. **metadataVersion:** 1.32.

## What it shows

One number, large: the latest value of one column. Below it, optionally:

- its **change** against a reference column of the same row (absolute, percent, or both), with a sign
  and an arrow, coloured by whether the move is good;
- a **trend line** (a sparkline) of the value's recent history.

The tile is read-only. It selects nothing, emits no link context and sends no command.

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

The declaration (both runtime copies are pinned to `metadata/vectors/view-types/core-view-types.json`,
ADR-0052 D2):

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
    { "id": "label",         "type": "string" },
    { "id": "prefix",        "type": "string", "default": "" },
    { "id": "suffix",        "type": "string", "default": "" },
    { "id": "decimals",      "type": "integer", "minimum": 0, "maximum": 10 },
    { "id": "change",        "type": "enum", "values": ["percent", "absolute", "both", "none"], "default": "percent" },
    { "id": "goodDirection", "type": "enum", "values": ["up", "down", "none"], "default": "up" },
    { "id": "trend",         "type": "boolean", "default": true },
    { "id": "trendPoints",   "type": "integer", "default": 60, "minimum": 2, "maximum": 240 }
  ]
}
```

Publish applies the pack-view rules to it (ADR-0045 D6 §2, ADR-0052 D3): `table` is required, `value`
must be bound, a bound column must exist with an accepted type, a `config` key must be an option with a
valid value. Also refused: `commands`, a `highlight` consume, any `settingDefaults` (the type consumes
no setting), and the type itself below 1.32. A `resubscribe` consume works as it does for a chart.

## Behaviour

**T1. Which row.** The tile shows the window's first row.
- With `time` bound, the window is the table's rows sorted by `time`, newest first, so the tile shows
  the **latest** row of a history table.
- With `time` unbound there is no sort, and the first row is the table's first. Bind a table with one
  row (an aggregate, a summary, one scoped instrument) or bind `time`.

**T2. The value.** The bound `value` of that row, formatted by T6, between `prefix` and `suffix`.
- No row: the tile shows *No value*.
- A row whose value is absent or not a finite number: the tile shows an em dash, and the change line
  is hidden.

**T3. The change** (`change` ≠ `none`, and `reference` bound and finite in the same row):
- absolute: `value − reference`;
- percent: `(value − reference) / |reference| × 100`, with two fraction digits. A zero reference has no
  percent: `percent` then shows nothing, and `both` shows the absolute only;
- a positive change shows `+` and ▲, a negative one `−` and ▼, a zero one `0` and no arrow.

The arithmetic is in double precision. It is for display, as the SDK's `num()` is: a decimal's own
value (T2) is formatted exactly, its difference is not.

**T4. Good and bad.** `goodDirection: up` paints a rise in the theme's success colour and a fall in its
error colour; `down` the reverse; `none` paints both in the secondary text colour. A zero change is
always the secondary text colour. Colour is never the only cue: the sign and the arrow carry the
direction (themes.md, WCAG 1.4.1). A token value is used only if the browser parses it as a colour
(`CSS.supports`), and is assigned through the CSSOM, never written into markup.

**T5. The trend** (`trend: true`). A line through up to `trendPoints` values, oldest at the left, scaled
to the values' own minimum and maximum (a flat run is a level line through the middle). Fewer than two
values draw nothing. Non-finite values are skipped.
- **With `time` bound** the trend is the window itself: the newest `trendPoints` rows, in `time` order and
  evenly spaced. The panel keeps no history. A re-scope (a linking `resubscribe`) replaces the window, so the
  trend is always the current scope's.
- **With `time` unbound** the trend is the values the tile has seen for its row: one point each time
  the value changes, placed by arrival order. It starts empty on mount and **restarts when the row's key
  changes**, which is what a re-scope of a keyed one-row table does. *Known limit:* a re-scope that
  keeps the same row key (a one-row summary whose key is a constant) keeps the earlier scope's points.
  The contract gives a rows panel no re-scope signal. That is a contract gap, filed as its own issue,
  not closed here.

**T6. Number format.** The viewer's locale, with grouping.
- `decimals` set: exactly that many fraction digits, for the value and the absolute change.
- `decimals` unset: a `decimal` value keeps its own fraction digits (formatted from its string, so it is
  exact, up to 20 digits); an `int64` has none; a `float64` shows up to 6.

**T7. Label.** `label` is shown above the value. Without it, the tile shows no caption of its own (the
panel's title is the caption). The tile's accessible name is `label`, else the region's label
(`ctx.regionLabel`). The sparkline is decorative (`aria-hidden`); the value and the change are text.

**T8. Text only.** `label`, `prefix` and `suffix` are written as text (`textContent`), never as markup.

**T9. Size.** The value's type scales with the tile (a CSS container query), from a 16px floor. The
change line and the trend scale with it. Long text is cut with an ellipsis, never wrapped over the
sparkline.

**T10. Visibility.** While the panel is hidden the tile does not paint. It repaints once on being shown.
The T5 history (time unbound) keeps recording while hidden, so the trend has no hole.

**T11. Problems.** An unbound or mistyped slot at runtime is the shell's problem state (ADR-0045 D8),
as for any declared type. The tile adds no problems of its own: every value it cannot show is T2's dash.

## Not in this release

- A time-scaled sparkline that shows gaps (the trend is evenly spaced, T5).
- A threshold colour (a value above or below a bound).
- Backfilling the time-unbound trend from history (contract 1 has none, ADR-0045 D3).
- Settings (a colour override): the tile reads the theme. A setting can be added with a declaration.
