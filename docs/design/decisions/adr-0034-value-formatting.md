# ADR-0034 — Value formatting: a type default, named formats, and a structured escape hatch

**Status**: Accepted
**Fixes**: #182 (a `format` field that is declared, carried, and read by nothing)
**Extends**: [ADR-0015](adr-0015-versioning-and-compatibility.md) (metadataVersion 1.13),
[ADR-0033](adr-0033-view-parameters-and-record-views.md) (the `record` view renders through the same
implementation)
**Date**: 2026-09-10

## Context

A view column may declare a `format`. Doc 07 documents it with examples (`"format": "price"`,
`"compactInt"`), the interpreter parses it, and `column-model.ts` resolves it onto
`ResolvedLeafColumn.format`. Nothing reads it. `formatCell` — the grid's only cell renderer — is
`value instanceof Uint8Array ? '…' : String(value)`, and the client contains no `Intl.NumberFormat`,
no `Intl.DateTimeFormat`, and no `toFixed` outside a contrast warning in the theme engine. ADR-0033's
`record` view repeated the hole independently through its own `text()`.

The visible consequence in demo-system: `cpuPercent` renders `12.437500000000002`, and `startTime` —
declared `timestamp` — renders `1757520220197000`. A column whose type the metadata states is rendered
as though it had no type at all.

Two requirements, from the request that surfaced this: formatting must be **easy to specify** for the
ordinary cases and **flexible enough to express a custom format in the app definition**.

### Constraints that decide most of the design

**A `decimal` arrives as a string.** The wire carries `{"decimalValue":"187.42"}` and the client
decodes it verbatim, precisely so that precision survives a value JS cannot represent. Formatting it
by way of `Number` would discard the reason it is a string — in a framework whose subject is prices,
that is the whole point of the type.

**Cell rendering is the hot path.** A streaming grid repaints cells per frame, so anything resolved
per-cell is resolved tens of thousands of times a second; `Intl.NumberFormat` construction in
particular is expensive. There is a precedent for the right altitude: `table-view.ts` maps the
SUBSCRIBED column type to `GridColumn.filterKind` once, at column-build time.

**Two views render cells independently.** The grid and the record view each stringify values
themselves today — which is how the defect reached the record view three weeks after the grid.

## Decision

### 1. Every column formats by its declared TYPE, before any metadata says anything

The default rendering comes from the column's type in the runtime SUBSCRIBED schema, and is
**locale-neutral and stable** (see §5):

| type | default rendering |
|---|---|
| `TIMESTAMP` | `2026-09-10 13:43:40` — fixed `YYYY-MM-DD HH:mm:ss` layout in the viewer's **local time zone** (§5). The carrier is int64 **micro**seconds |
| `DECIMAL` | the carrier's digits, **expanded out of exponent form** and otherwise untouched: `187.42` stays `187.42`, `1E+10` becomes `10000000000`. No rounding, no padding, no grouping — see §3 |
| `FLOAT64` | at most **6 fraction digits**, trailing zeros trimmed (`12.4375`, `123456.789`) |
| `INT64` | digits, no grouping |
| `BOOL` | `true` / `false` |
| `BYTES` | `…` (unchanged: a binary column has no text) |
| `STRING`, `ENUM` | the value |

This is the **easy** half, and it is most of the reported defect: `startTime` renders as a time with no
metadata written at all.

`FLOAT64`'s default is a judgement rather than an identity: `String(12.437500000000002)` is the exact
double and is not what anyone means to display. It is a bound on **fraction digits, not on significant
digits** — a significant-digit bound would round `123456.789` to `123457`, destroying the integer part
to suppress noise in the fractional one. Any column wanting a different answer says so.

It has one **deliberate escape, at both ends of the scale**: below `1e-6` and at or above `1e21` the
value keeps JS's own rendering (`1e-7`). Six fraction digits would render `1e-7` as `0`, and that is
not a rounding but a false statement — a price that is small is not a price that is zero. Written down
because an exception nobody records is a bug waiting to be "fixed".

### 2. `format` names a FORMAT, or spells one out

```jsonc
{ "ref": "cpuPercent", "format": "percent1" }                                          // named
{ "ref": "cpuPercent", "format": { "kind": "number", "decimals": 1, "suffix": "%" } }   // spelled out
```

**Named formats** are a closed, framework-owned set — the easy path, and an enum publish can check:

| name | renders | for |
|---|---|---|
| `integer` | `1,234` | counts |
| `decimal1` … `decimal6` | `12.4` | a fixed number of decimals, grouped |
| `price` | `1,234.56` | a money amount with no currency symbol (two decimals, grouped) |
| `percent1`, `percent2` | `12.4%` | rates already expressed as percent |
| `byteSize` | `1.2 GB` | sizes in bytes |
| `compactInt` | `1.2M` | large counts |
| `date`, `time`, `datetime` | the viewer's locale | timestamps, locale-aware by choice |
| `isoDateTime` | `2026-09-10T17:43:40Z` | machine-readable, always UTC |
| `carrier` | the value exactly as received, exponent form included | escape hatch out of the type default |

`price` exists because doc 07's own example used it, and because "a money amount without a currency
symbol" is the commonest financial column there is. `byteSize` is named for what it formats — a number
of bytes — and not `bytes`, which is the name of a column TYPE and would read as its renderer.

**A structured format** is the flexible path, and it is not a hand-picked field list. A `number` (or
`currency`) format is an **allow-listed pass-through of `Intl.NumberFormat` options**, plus the three
things Intl has no opinion about:

```jsonc
{ "kind": "number", "signDisplay": "always", "maximumFractionDigits": 1 }   // +12.4 / -12.4
{ "kind": "number", "minimumIntegerDigits": 4, "useGrouping": false }        // 0042
{ "kind": "number", "notation": "compact" }                                  // 1.2M
{ "kind": "number", "style": "unit", "unit": "megabyte", "unitDisplay": "short" }
{ "kind": "currency", "currency": "USD", "currencySign": "accounting" }      // (1,234.56)
{ "kind": "number", "maximumFractionDigits": 2, "prefix": "≈", "scale": 0.01 }
```

| passed through to `Intl.NumberFormat` | added by us |
|---|---|
| `style`, `unit`, `unitDisplay`, `currency`, `currencySign`, `signDisplay`, `notation`, `compactDisplay`, `useGrouping`, `roundingMode`, `minimumIntegerDigits`, `minimumFractionDigits`, `maximumFractionDigits`, `minimumSignificantDigits`, `maximumSignificantDigits` | `prefix`, `suffix`, `scale` |

An **allow-list**, not a spread: an unknown key is rejected at publish rather than handed to a
constructor that would throw at render time, and the list is what publish validates against. `decimals`
survives as sugar for the min/max pair, because "two decimal places" is the request an app actually
has.

This is what makes the answer to *"how do I express a format you did not anticipate?"* be **"in the
metadata"** for anything `Intl` can already do — a sign on every value, zero padding, compact notation,
scientific notation, a unit, accounting negatives, a rounding mode. None of it needs a front-end change,
and none of it needed us to guess the list in advance.

**The boundary, stated rather than discovered.** A format that `Intl` cannot express — interleaved
literal text, a per-value conditional, a bespoke digit grouping — is a framework change: a new key on
the allow-list or a new `kind`, with a version bump. That is the price of having no pattern grammar,
and it is the trade this ADR makes deliberately: a grammar would move that boundary but put a parser
in two languages that must agree forever.

`currency` stays its own kind rather than a `prefix`, because a currency is not a prefix: placement,
grouping, the negative form and the symbol itself are all locale-and-code dependent, and Intl knows
every one of them. A `prefix` that happened to be `"$"` would be right in one locale and wrong in the
next.

**No pattern grammar.** `"#,##0.0"` and `"yyyy-MM-dd HH:mm"` are familiar, and they are a language: one
that publish must parse to validate, that the client must parse to render, and that the two must agree
about forever — the drift risk CLAUDE.md names, for expressiveness a structured object already has. A
structured spec is checkable field by field in both languages with no parser on either side.

`scale` covers the case a pattern language is usually reached for: a value stored in one unit and shown
in another (basis points as a percent, cents as currency). It multiplies before rounding.

### 3. A decimal is formatted from its STRING, never through a float

A `DECIMAL` column's value is a string, and it stays one: the renderer **never calls `Number()` on it**.
`Number("0.1234567890123456789")` is a different value, and a framework that shows prices must not
quietly round one in the renderer.

That constraint does not require hand-rolled decimal arithmetic, which was this section's first draft
and would have been a rounding implementation to get subtly wrong. `Intl.NumberFormat.prototype.format`
**accepts a string and preserves its precision** — measured, not assumed:

```
Number("0.1234567890123456789").toFixed(18)   → 0.123456789012345677   ← the digits are already gone
Intl.NumberFormat(…).format("0.1234567890123456789") → 0.123456789012345679   ← exact
Intl.NumberFormat("en-US", {style:"currency", currency:"USD"}).format("12345.678") → $12,345.68
Intl.NumberFormat("en-US").format("1E+10") → 10,000,000,000
```

So a **declared** numeric or currency format passes the decimal carrier to the resolved `Intl`
formatter **as a string**, which settles rounding, grouping and currency for a decimal at no extra
cost. This is Intl.NumberFormat V3, which shipped well below the project's Safari ≥ 16.4 floor (A4);
slice 1 verifies that on the floor rather than trusting this paragraph.

**The type DEFAULT does not go through `Intl` at all.** §1 asks for the carrier's digits untouched —
no rounding, no padding, no grouping, no locale — and asking a formatter whose purpose is all four to
do none of them is a configuration to get subtly wrong rather than a simplification. The default path
is exponent expansion and nothing else: a string in, a string out. The two paths are named separately
here because they are separate code, and the invariant they share — `Number()` is never called on a
decimal — belongs to both.

The observable rules are contract regardless of implementation:

- **Carrier shape.** `[-+]?digits[.digits][eE[-+]digits]`. **Exponent form is expanded** — at the type
  default as much as under a declared numeric or currency format, `carrier` being the one format that
  preserves it, which is what it is for — Java's `BigDecimal.toString()` emits scientific notation
  at some scales, so a server that never intended it can produce `1E+10`, and showing that to a reader
  of a price column is the same defect as showing an epoch in a timestamp column.
- **Rounding is half-up, away from zero** (`roundingMode: "halfExpand"`), stated explicitly rather than
  left to a default: `0.995` at two places is `1.00`. Half-even is what a clearing system wants and is
  not a rendering decision — a column needing it needs it in the pipeline, where the value is exact.
- **Sign** renders once, before any prefix, and a value that rounds to zero from below renders `0.00`,
  never `-0.00` (`signDisplay: "auto"` with a negative-zero guard).
- **Trailing zeros** are padded to `decimals` and never trimmed: a price column jittering between `1.5`
  and `1.50` is hard to read down a page.
- **Grouping** applies to the integer part, by locale.
- **A malformed carrier, an empty string, or `undefined`** renders **empty** — not `NaN`, not the raw
  text, and not a thrown error.
- **An expansion is bounded**, at the exponent's digit count and at the expanded length. `'0'.repeat(n)`
  throws past the maximum string length, and this code is fed values straight off the wire — so
  `1e999999999999` would take out the cell, and with it the clipboard and search that share the call.
  A carrier too extreme to expand is shown **as it came**: refusing to expand is a rendering decision,
  and it beats refusing to render. A renderer is not the place to discover a bad value, and `NaN` in a
  price column is worse than a blank.

`scale` is **rejected at publish for a decimal column**: multiplying by a float is precisely the
operation this section exists to prevent. A decimal that needs rescaling needs it in the pipeline.

### 4. One implementation, resolved once per column

The formatter lives in `@soliscode/components` beside the cell renderer it replaces:

```ts
resolveFormatter(format: ColumnFormat | undefined, columnType: number): ColumnFormatter
interface ColumnFormatter {
  /** What the user SEES. */
  text(value: FieldVal | undefined): string;
  /** The carrier as text, for matching only — never displayed. */
  raw(value: FieldVal | undefined): string;
}
```

`raw` makes no formatting decisions at all, and is defined per type so two implementations cannot
disagree about it:

| type | `raw` |
|---|---|
| `STRING`, `ENUM` | the value |
| `INT64`, `FLOAT64` | the number as JS prints it |
| `TIMESTAMP` | the epoch **microseconds**, as digits — which is the point: it is what an external system or a support ticket quotes |
| `DECIMAL` | the carrier **verbatim**, exponent form included. `text` shows it expanded, so the two together match a user searching either way |
| `BOOL` | `true` / `false` |
| `BYTES` | empty — a binary column has nothing to match, and matching its `…` placeholder would match every one of them |
| `undefined` | empty |

**Resolved once per column**, at the point `table-view.ts` already resolves `filterKind`, and stored on
the resolved column so the `Intl` instances are built once. Per cell the cost is one call through a
closure.

**Lifetime is the resolved column's.** The formatter is a property of `ResolvedLeafColumn`, so it is
rebuilt exactly when that column is — a live metadata re-adoption (O8), a fresh SUBSCRIBED schema after
a re-subscribe, a virtual table whose derived schema changed, a column-layout change. There is no
separate cache to invalidate, which is the point of putting it there: a formatter with its own lifetime
is a formatter that outlives the type it was built for.

**Every surface that turns a value into text calls it**, so what a user sees, searches and copies
cannot disagree: grid cells, the tree-cell label, the clipboard copy, quick search, and the record
view's fields. `formatCell` is deleted. The record view keeps the SUBSCRIBED column **types**, not just
their ids, which is the one thing it lacks today.

**Quick search skips `BYTES` columns entirely** — both halves. `raw` is empty for them by the table
above, but `text` is `…` for every binary value, so a search for `…` would match every row and a
search for anything else would match none. A column whose every cell renders identically is not
searchable, and pretending otherwise is worse than excluding it.

**For every other column, quick search matches `text` OR `raw`.** Matching only the formatted text breaks the searches a user
actually performs: a timestamp shown as `2026-09-10 13:43:40` would stop matching an epoch a support
ticket quotes, a `compactInt` shown as `1.2M` would stop matching `1234567`, and a rounded price would
stop matching the exact figure in the source system. Matching only the raw carrier is the mirror
failure — the user cannot search for what is on their screen. Both, and the union is cheap because both
strings are produced by the same resolved formatter.

**When the runtime type contradicts the format, the type default wins.** Publish checks the format
against the table's declared columns (§6), but a virtual table's schema is derived and can change
without a republish, so a `time` format can meet a `string` column at runtime. The client falls back to
the type default rather than rendering garbage, and counts it — a wrong renderer is a defect to find,
not an exception to throw into a panel.

### 5. Locale and time zone

**Type defaults are locale-neutral, and timestamp defaults are time-zone dependent.** The layout of a
default is fixed — `YYYY-MM-DD HH:mm:ss`, numbers ungrouped — so it does not change with the viewer's
locale. The *instant it names* is rendered in the viewer's **local time zone**, because a person
reading a process start time means their own clock, and a default of UTC would be wrong for everyone
not in it.

Both halves are worth stating because they pull apart: the layout is stable and the value is not. A
test asserting a formatted timestamp **must pin the time zone**; a test asserting a number's default
layout need pin nothing. Saying "defaults need no pinning" would have been half true, which is the
worse kind.

**Named and structured formats are locale-aware**, because that is what an app opts into when it asks
for one: `date`/`time`/`datetime` follow the viewer's locale, grouping follows it, and `currency`
follows it and the currency code together. A structured `time` may pin a `timeZone` (`"UTC"` being the
case that matters in this domain), and `isoDateTime` is always UTC by definition.

Tests that assert locale-sensitive output must pin the **locale**; tests that assert any formatted
timestamp, default or declared, must pin the **time zone**.

There is deliberately **no app-wide locale setting** in this ADR. Doc 07's settings example shows an app
declaring a "Price format" setting, which suggests a user preference feeding column rendering; that is a
settings-to-format binding, it needs a story for which columns a preference applies to, and nothing asks
for it today.

### 6. Validation

**At publish**, where the table's declared column types are known: a named format is in the closed set;
a structured format's `kind` is known, **every key is on the allow-list** (§2 — an unknown one is
rejected here rather than thrown by a constructor at render time), and its fields are of the right type
and range (fraction digits 0..20 as `Intl` allows, an enumerated `signDisplay`/`notation`/`style`, a
valid IANA `timeZone`, a well-formed ISO-4217 `currency`); `scale` is absent on a decimal column; and
the format is compatible with the column's type, by this matrix rather than by each implementation's
reading of "compatible":

| format | `INT64` | `FLOAT64` | `DECIMAL` | `TIMESTAMP` | `STRING`, `ENUM` | `BOOL` | `BYTES` |
|---|---|---|---|---|---|---|---|
| `integer` | ✅ | ✅ | ✅ | ❌ | ❌ | ❌ | ❌ |
| `compactInt`, `byteSize` | ✅ | ✅ | ❌² | ❌ | ❌ | ❌ | ❌ |
| `decimal1`…`decimal6`, `price`, `percent1`, `percent2` | ✅ | ✅ | ✅ | ❌ | ❌ | ❌ | ❌ |
| `number`, `currency` (structured) | ✅ | ✅ | ✅ | ❌ | ❌ | ❌ | ❌ |
| `date`, `time`, `datetime`, `isoDateTime`, `time` (structured) | ✅¹ | ❌ | ❌ | ✅ | ❌ | ❌ | ❌ |
| `carrier` | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ❌³ |

¹ An `INT64` carrying epoch microseconds is the one honest reason to point a time format at a
non-timestamp column: a virtual table's derived schema can widen a timestamp to an integer. It is
allowed rather than argued about, and it is why the client's fallback (below) exists at all.

² Both **rescale** — `1.2M`, `1.2 GB` — and rescaling a decimal is the operation §3 rejects `scale`
for. A `DECIMAL` is a value someone chose to keep exact; these two formats exist to make a value
inexact, so pointing one at a decimal is a contradiction the schema can simply refuse. A column that
wants a compact summary of an exact value wants a derived column, computed where the value still is
exact. (`integer` and `decimalN` stay allowed: they round to a stated place, which is what a reader
asked for, rather than dividing by a magnitude the reader has to infer.)

³ `carrier` means "the value exactly as received", and a `BYTES` value is not text — its carrier is a
byte array. `BYTES` keeps its `…` and has no way out, which costs nothing: a column with no
displayable value has no format worth choosing.

**A currency or number format on a `DECIMAL` column is not a special case**: §3's rule is that the
carrier string reaches `Intl` unparsed, and `Intl.NumberFormat` formats a string in every style,
currency included. Nothing about grouping, accounting negatives or symbol placement requires a float.

**On the client**, which has no publish step and can meet a document from a newer minor or a schema
that changed under it: an unknown name, an unknown `kind`, an out-of-range field or an incompatible
runtime type all fall back to the **type default**. Never the raw carrier — a document the client only
partly understands should degrade to correct-and-plain, not to the noise this ADR exists to remove.

## Consequences

**Positive.** The reported defect closes without metadata for the type half, and a schema field that
already exists starts meaning something. One implementation across every surface that turns a value into
text, so those cannot drift. Decimal precision survives rendering, which today it would not.

**Negative.** A closed set of named formats is a set that will want extending, and each addition is a
version bump. The structured escape hatch is a second shape for the same field. Quick search matching
two strings per cell is more work per keystroke than matching one, bounded by the loaded window.

**The type-default layer changes what existing applications display**, with no metadata change to point
at — `startTime` in demo-system moves from an integer to a date. Since Application Definitions are
deployed independently of client builds, the same 1.12 document renders differently before and after a
client upgrade. This ships as a **bug fix rather than behind a version gate**: the current rendering of
a declared `timestamp` is a raw carrier, nobody can be depending on it deliberately, and gating a fix
behind a minor would require every existing app to be republished to get correct output. The risk is
recorded here rather than discovered in a release note.

**Not addressed.** Chart axis and tooltip formatting, which echarts does through its own formatters —
aligning the two is worth doing and is not this ADR. A user-level formatting preference (§5). Per-cell
conditional formatting (colour by threshold), which is presentation logic rather than value rendering.

## Follow-up obligations

*Docs to update*, in the slice that changes what they describe:

- [system/07-metadata-schema.md](../system/07-metadata-schema.md) — `format` becomes real: the named
  set, the structured shape, the type defaults, and the `metadataVersion` history. Its `compactInt`
  example is in the named set; its `price` example is too, deliberately.
- [features/tables.md](../features/tables.md) — the `columns[]` line listing `format`.
- [components/frontend/grid.md](../components/frontend/grid.md) — the cell renderer, and quick search
  matching formatted **or** raw.
- [components/frontend/app-shell.md](../components/frontend/app-shell.md) — the `record` view renders
  through the same resolver.

*Versioning.* **1.13** for §2's `format` shape. §1's type defaults are a rendering fix with no metadata
surface and ride no bump — see the Consequences note, which states the rollout risk rather than leaving
"no version bump" to imply "no behaviour change".

## Implementation slices

1. **The type default and the one implementation.** `resolveFormatter` with `text`/`raw`, resolved per
   column, consumed by the grid (cells, tree labels, clipboard, quick search) and the record view;
   `formatCell` deleted; the record view keeps column types. No schema change, no bump — and demoable
   on its own: `startTime` in demo-system stops being an integer.
2. **metadataVersion 1.13: `format`.** The named set and the structured shape, publish validation
   (§6, including `scale` on a decimal), the client's degrade-to-default, cross-language vectors, and
   demo-system declaring `cpuPercent` to one decimal and its byte columns as sizes.

## Testing

Each fails when the property is removed, rather than restating it:

1. A `timestamp` column renders as a date-time **with no `format` declared** — the defect as reported.
2. A `decimal` carrier with more precision than a double can hold formats to two places **exactly**,
   asserted on the digits. The mutation that catches it is the obvious implementation:
   `Number(value).toFixed(2)`.
3. Decimal edge cases, each its own case because each is a different rule: `0.995`→`1.00` (half-up
   with carry into the integer part), `-0.004`→`0.00` (never `-0.00`), `1.5`→`1.50` (padding),
   `1E+10`→`10000000000` (exponent expansion, **at the type default as well as under a format**),
   `""` and a malformed carrier → empty rather than `NaN`.
3a. `raw` is the carrier verbatim for a decimal while `text` shows it expanded — asserted on the same
   `1E+10` value, since it is the one case where the two deliberately differ.
4. `scale` on a decimal column is rejected at publish; on a float column it is applied.
5. The value a cell shows, the value the clipboard receives, and the value the record view shows are the
   **same string** for a formatted column — one assertion per surface, because a formatter wired into
   one of them is the shape this ADR exists to prevent.
6. Quick search matches **both** the formatted text and the raw carrier: a `compactInt` column shown as
   `1.2M` matches `1.2M` and `1234567`, and asserting only one of those passes against half the rule.
7. An unknown named format, and a `time` format meeting a runtime `string` column, both fall back to the
   **type default** — not to the raw carrier, and not to an error.
8. The formatter is constructed **once per column**, not per cell: asserted by counting constructions
   across a render of many rows, since this is a performance property no output can reveal.
9. The formatter is **rebuilt** when a live metadata update changes a column's format, and when a
   re-subscribe brings a schema whose type for that column changed — the lifetime rule, which a test
   that only ever renders one schema cannot see.
