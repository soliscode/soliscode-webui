# ADR-0034 — Value formatting: a type default, an ICU pattern, and an `Intl` escape hatch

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

### 2. `format` is a PATTERN — the one the app author already knows

```jsonc
{ "ref": "cpuPercent", "format": "0.0'%'" }
{ "ref": "rssBytes",   "format": "#,##0" }
{ "ref": "pnl",        "format": "+#,##0.00;-#,##0.00" }
{ "ref": "startTime",  "format": "yyyy-MM-dd HH:mm:ss" }
```

One field, one string, **and the author never writes a `kind`**: the column's **declared** type
chooses the grammar — `TIMESTAMP` reads the string as a date pattern, `INT64`/`FLOAT64`/`DECIMAL` as a
number pattern. The type is already in the document, so asking the author to restate it would be asking
twice.

**That resolution happens once, at publish, and is carried.** It is never re-derived at render from
whatever type the runtime schema currently holds, because that would not be decidable: `#,##0.00` is
*also* a perfectly valid LDML date pattern — every character in it is a literal — so a column a virtual
table retypes from `FLOAT64` to `TIMESTAMP` would raise no contradiction to detect. The client would
render the literal text `#,##0.00` in every cell and call it a success. Re-reading a string against
whatever type arrives is not a fallback; it is a silent wrong answer. §6 says where the resolved kind
comes from when publish cannot see the type.

**Neither grammar is ours.** Numbers use the **ICU/CLDR decimal pattern** — what `java.text.DecimalFormat`
and ICU4J implement, and what any Java, C++ or spreadsheet author has already written. Dates use the
**Unicode LDML field symbols of [UTS #35](https://unicode.org/reports/tr35/tr35-dates.html)** — what
`date-fns` and Luxon implement. Both are specified elsewhere, by someone else, and already have a
reference implementation we can test against (§6). That is the difference between adopting a language
and inventing one.

| pattern | value | renders | |
| --- | --- | --- | --- |
| `#,##0.00` | `1234.5678` | `1,234.57` | the ordinary case |
| `#,##0.00;(#,##0.00)` | `-1234.5678` | `(1,234.57)` | a distinct negative form — no minus sign |
| `+#,##0.0;-#,##0.0` | `12.34` | `+12.3` | a sign on every value |
| `0.0'%'` | `12.345` | `12.3%` | a literal `%`, no rescale |
| `#,##0.0%` | `12.345` | `1,234.5%` | `%` outside quotes rescales by 100 |
| `##0.0‰` | `0.12345` | `123.5‰` | per-mille; no grouping, because `##0` asks for none |
| `¤#,##0.00` | `1234.5678` | `$1,234.57` | symbol, placement and negative form from the locale |
| `#,##0.05` | `1234.5678` | `1,234.55` | a rounding increment |
| `0.###E0` | `1234.5678` | `1.235E3` | scientific |
| `@@@` | `1234.5678` | `1230` | three significant digits |
| `#,##,##0.00` | `12345678` | `1,23,45,678.00` | secondary grouping |
| `*_#,##0.00` | `1.5` | `____1.50` | padded to the pattern's own width |
| `*_#,##0.00` | `1234.5678` | `1,234.57` | …and untouched when already that wide |
| `0000` | `42` | `0042` | zero padding |
| `#.##` | `1.5` | `1.5` | `#` is optional, so no trailing zeros |

Every row above is **measured output from ICU4J 77.1**, not written from memory — an earlier draft of
this table stated four of them wrongly, which is the argument for §6's oracle in miniature.

| date pattern | renders |
| --- | --- |
| `yyyy-MM-dd HH:mm:ss` | `2025-09-10 16:03:40` |
| `dd MMM yyyy` | `10 Sep 2025` |
| `EEEE, d MMMM yyyy` | `Wednesday, 10 September 2025` |
| `h:mm:ss a` | `4:03:40 PM` |
| `yyyy-MM-dd'T'HH:mm:ss'Z'` | `2025-09-10T16:03:40Z` — a literal `T` and `Z` |
| `HH:mm z` | `16:03 UTC` |
| `QQ yyyy` | `03 2025` — a NUMERIC quarter; `QQQ`/`QQQQ` are rejected, see below |
| `HH:mm:ss.SSSSSS` | `16:03:40.197231` — **microseconds**, see below |

Measured from ICU4J 77.1 at `UTC` for the carrier `1757520220197231` (epoch micros) — except the last
row, which ICU4J **cannot** produce and which §6 explains.

**The date grammar is a SUBSET of LDML, and the line is "what we can render correctly".** Every symbol
above resolves through `Intl.DateTimeFormat`, which is what keeps the calendar, the locale and the time
zone someone else's problem. Symbols `Intl` has no field for — `D` day-of-year, `e`/`c` local weekday,
`w`/`W` week-of-year/month, `F`, `v`/`V` generic zone, `A`, `u`/`U`/`r`/`g`, and the TEXTUAL quarter
forms `QQQ`/`QQQQ` — are **rejected at publish**, not approximated. ICU accepts them, so this is
deliberate extra strictness of the same kind §6 records for the decimal grammar: an approximation of a
date field is a wrong date, and a wrong date is worse than a refused pattern. (`Q`/`QQ` survive because
a quarter NUMBER is arithmetic on the month; `QQQ` would need quarter names, which no `Intl` field
supplies.)

**The pattern's `,` and `.` are symbol PLACEHOLDERS, not literal characters.** This is the property that
makes a pattern more locale-correct than any hand-assembled prefix/suffix, and it is the reason the
"patterns hard-code ASCII separators" objection to this design was wrong — measured against the
reference implementation, one pattern, three locales:

```
#,##0.00   en_US            → 1,234,567.89
#,##0.00   de_DE            → 1.234.567,89
#,##0.00   hi-IN-u-nu-deva  → १,२३४,५६७.८९
```

A pattern therefore states **layout** — which digits are required, where grouping falls, what literals
sit around it — while the **symbols** stay the viewer's. §5 says the same thing about time zones.

**The object form** is the escape hatch, and it is a **discriminated union**: exactly one of
`pattern` or `intl`, with the `Intl` options **nested** rather than spread as siblings.

```jsonc
{ "pattern": "#,##0.00", "roundingMode": "halfEven" }         // a knob no pattern carries
{ "pattern": "¤#,##0.00", "currency": "USD" }                  // ¤ needs a code (§6)
{ "pattern": "HH:mm:ss", "timeZone": "UTC" }
{ "pattern": "yyyy-MM-dd", "kind": "time" }                    // an INT64 carrying epoch micros

{ "intl": { "notation": "compact" } }                          // 1.2M
{ "intl": { "style": "unit", "unit": "byte", "unitDisplay": "short" } }
{ "intl": { "dateStyle": "medium", "timeStyle": "short" } }    // the VIEWER's locale ORDER
```

The nesting is the point, and it is worth the extra braces. A flat object discriminated by the mere
*presence* of `pattern` would make `currency`, `roundingMode` and `timeZone` mean — and validate —
differently depending on a sibling key, so adding or deleting `pattern` would silently re-interpret its
neighbours. Nested, every key belongs to exactly one shape and has exactly one meaning.

The `intl` shape is the honest home for the things a fixed pattern is the wrong shape for:
**magnitude-adaptive** output (`compact` notation, unit selection), **locale-ordered** dates (a pattern
fixes the field order; `dateStyle` asks the locale to choose it), and anything else `Intl` grows that
CLDR has no pattern syntax for.

The bare string stays the authoring surface: `"0.0'%'"` is sugar for `{ "pattern": "0.0'%'" }`, and
publish lowers it to the discriminated form, and resolves the grammar from the column's declared
type (§6) as it goes.

| shape | keys |
|---|---|
| `pattern` | `pattern`, `roundingMode`, `currency`, `timeZone`, `kind` |
| `intl`, passed through — NUMBER grammar | `style`, `unit`, `unitDisplay`, `currency`, `currencySign`, `signDisplay`, `notation`, `compactDisplay`, `useGrouping`, `roundingMode`, `minimumIntegerDigits`, `minimum`/`maximumFractionDigits`, `minimum`/`maximumSignificantDigits` |
| `intl`, passed through — DATE grammar | `dateStyle`, `timeStyle`, `timeZone` |
| `intl`, added by us | `prefix`, `suffix`, `scale` |

This table is the allow-list §6 validates against, so it lists **every** legal key — an allow-list
that omits a key the ADR's own examples use is a validator that rejects its own documentation.

An **allow-list**, not a spread: an unknown key is rejected at publish rather than handed to a
constructor that throws at render time. The list is **per grammar**, so a `dateStyle` on a numeric
column is not merely an unknown key but a key from the other grammar, and the error says so.

**`Intl`'s own ranges differ per key**, and are recorded here because a single shared range was wrong
twice over: a significant-digit count of **1..21** (zero raises), integer digits **1..21**, fraction
digits **0..100**. A first draft applied one 0..21 rule to all five, called it one rule rather than
five near-identical ones, and both rejected a fraction count `Intl` renders and accepted a significant
count `Intl` raises for.

**Rounding defaults to `halfExpand`** — half away from zero, `0.995` at two places is `1.00` — because
it is what a reader means by "round to two places", and it is `Intl`'s own default, so the pattern path
and the `Intl` path agree without either being configured. Modes are named per **ECMA-402**
(`halfExpand`, `halfEven`, `halfTrunc`, `expand`, `trunc`, `ceil`, `floor`, `halfCeil`, `halfFloor`),
not per Java, because the client is where rendering happens. Every one but `halfCeil`/`halfFloor` maps
to a `java.math.RoundingMode`, which matters only to the test oracle (§6).

**Sub-millisecond fields are real.** A `TIMESTAMP` carries epoch **microseconds**, and `HH:mm:ss.SSSSSS`
renders all six digits — from the carrier, not through `Date`, which cannot hold them. A structured
`timeStyle` cannot express it at all. This is the smallest illustration of the general point: a pattern
reaches places an options object does not — and, per §6, one of the few places the oracle cannot follow
it.

#### Why a pattern, having first rejected one

An earlier draft of this ADR decided the opposite — a closed set of named formats plus a structured
`Intl` options object — on the grounds that a grammar is *"one that publish must parse to validate, that
the client must parse to render, and that the two must agree about forever."* That reasoning survives
only if the grammar is ours. It is not:

- The grammar is **specified**, by UTS #35 and the CLDR number-pattern spec, so "agree about forever"
  means agreeing with a published standard rather than with each other's memory.
- It has a **reference implementation on both sides of the fence** — ICU4J on the JVM — so the shared
  vectors can be checked against ICU itself rather than against our own reading of it (§6). Two
  hand-written halves agreeing with each other is exactly the drift this project's vectors exist to
  catch; a reference oracle is strictly stronger.
- The expressiveness ceiling of an options object is **the union of what `Intl` happens to implement**,
  and it is not reachable from metadata: a distinct negative subpattern, a rounding increment, padding,
  interleaved literals, and microsecond fields all sit outside it. Every one of those is a front-end
  change under the options design, which is precisely the constraint this ADR was asked to remove.

What it costs, stated plainly: a decimal-pattern renderer in TypeScript (digit arithmetic on the
carrier string, §3) and a parse-only validator in Java, neither of which exists today. The mitigation is
the oracle, not optimism.

### 3. A decimal is formatted from its STRING, never through a float

A `DECIMAL` column's value is a string, and it stays one: the renderer **never calls `Number()` on it**.
`Number("0.1234567890123456789")` is a different value, and a framework that shows prices must not
quietly round one in the renderer.

There are now **three** paths that can turn a decimal into text, and the invariant belongs to all three.

**The `Intl` path** (§2's object form without a `pattern`) hands the carrier over **as a string**.
`Intl.NumberFormat.prototype.format` accepts one and preserves its precision — measured, not assumed:

```
Number("0.1234567890123456789").toFixed(18)   → 0.123456789012345677   ← the digits are already gone
Intl.NumberFormat(…).format("0.1234567890123456789") → 0.123456789012345679   ← exact
Intl.NumberFormat("en-US", {style:"currency", currency:"USD"}).format("12345.678") → $12,345.68
Intl.NumberFormat("en-US").format("1E+10") → 10,000,000,000
```

This is Intl.NumberFormat V3, which shipped well below the project's Safari ≥ 16.4 floor (A4); slice 1
verifies that on the floor rather than trusting this paragraph.

**The PATTERN path** (§2's string form) cannot delegate, because no `Intl` option expresses a negative
subpattern, a rounding increment or padding — so it does the digit work itself, and it does it on the
carrier string throughout:

0. **Select the rounding strategy from the pattern**, because ICU has three and they are mutually
   exclusive: fraction digits (`0.00`), **significant** digits (`@@##`), or a **rounding increment**
   (`#,##0.05`). A pattern names exactly one; an implementation that assumes the first renders `@@##`
   and `#,##0.05` as ordinary decimals, silently.
1. **Rescale** for `%` / `‰` / `scale` by moving the decimal point in the string — exact, no
   multiplication.
2. **Split off the exponent**, if and only if the pattern has an `E`: normalise to a mantissa with the
   integer-digit count the pattern asks for, and keep the exponent aside. From here, everything below
   applies to the **mantissa**; the exponent is rendered separately by its own digit count and joined
   at the end. Rounding after grouping, or grouping a value that still has an exponent on it, are both
   wrong answers.
3. **Round** by the strategy from step 0, in the requested mode, by digit arithmetic on the string.
   This is the piece this ADR hand-writes, it is the piece most easily got subtly wrong, and §6's
   oracle exists for it specifically.
4. **Pad** to the pattern's minimum integer and fraction digits.
5. **Group** the integer part by the **pattern's** grouping — primary and, where the pattern gives two
   comma positions, secondary.
6. **Substitute the locale's symbols** — group separator, decimal separator and minus sign read once
   from `Intl.NumberFormat(locale).formatToParts(…)`, and the **digits themselves** offset from the
   locale's zero digit (`format(0).codePointAt(0)`), which is the step a `0`-`9` implementation
   forgets. Verified against every decimal numbering system probed (Devanagari, Arabic-Indic,
   Bengali): offsetting ASCII digits onto the locale zero reproduces `Intl`'s own output exactly.
7. **Affix** the prefix and suffix of the **active subpattern**. A declared negative subpattern
   *replaces* the affix pair outright, sign included — it is not a minus sign plus decoration.
8. **Pad to the output width**, if and only if the pattern has a `*`. This is ICU's `formatWidth`: it
   measures the **finished string, affixes included**, and inserts the pad character at the position
   the `*` marks. It is last precisely because it is the only step that measures output rather than
   digits, and modelling it as integer-digit padding — the obvious mistake — gives a different answer
   for every value that has a prefix.

No step converts to a number, so an 18-digit carrier survives all nine. The sequence is written down
because the order is load-bearing at four separate points — strategy before rounding, exponent before
grouping, symbols after grouping, and output-width padding after the affixes — and an earlier draft of
this section listed five steps that covered neither `@`, nor `E`, nor what `*` actually measures.

**The pattern owns LAYOUT; the locale owns SYMBOLS.** That division is ICU's, not ours, and it has a
consequence worth stating before someone files it as a bug: in a locale whose default grouping is not
uniform-3, the two paths differ on purpose.

```
                       12345678 in en-IN
  Intl path            1,23,45,678    the locale's 3-2-2 grouping
  pattern "#,##0"      12,345,678     the PATTERN's grouping, which is what it asked for
  pattern "#,##,##0"   1,23,45,678    ask for 2-then-3 and get it in every locale
```

Both are correct answers to different questions, and an author who wants the locale to choose the
grouping has the `Intl` path to say so. What must not happen is a pattern silently acquiring the
locale's grouping, because then `#,##0` means something different in each locale and the pattern has
stopped being a layout. Confirmed against the reference implementation: `#,##0.00` under a Devanagari
locale renders `१,२३४,५६७.८९` — the locale's digits, the pattern's grouping.

**The type DEFAULT does not go through either.** §1 asks for the carrier's digits untouched — no
rounding, no padding, no grouping, no locale — and asking a formatter whose purpose is all four to do
none of them is a configuration to get subtly wrong rather than a simplification. The default path is
exponent expansion and nothing else: a string in, a string out.

The observable rules are contract regardless of implementation:

- **Carrier shape.** `[-+]?digits[.digits][eE[-+]digits]`. **Exponent form is expanded** on all three
  paths — Java's `BigDecimal.toString()` emits scientific notation at some scales, so a server that
  never intended it can produce `1E+10`, and showing that to a reader of a price column is the same
  defect as showing an epoch in a timestamp column. A column that *wants* exponent form asks for it:
  `0.###E0`.
- **Rounding defaults to half away from zero** (`halfExpand`): `0.995` at two places is `1.00`. It is
  a default, not a rule — §2 lets a column declare any ECMA-402 mode, and a `halfEven` column is a
  legitimate request rather than a sign the pipeline is wrong.
- **Sign** renders once, and a declared negative subpattern owns the whole negative form, sign
  included — `#,##0.00;(#,##0.00)` renders parentheses and **no** minus. A value that rounds to zero
  from below renders **`-0.00`**, which is ICU's answer and the one this framework keeps: it says
  "negative, below the displayed precision", and suppressing it would hide the direction of every
  small loss in a column of them. An app that wants the sign gone says so *in the grammar* —
  `#,##0.00;#,##0.00`, a negative subpattern carrying no minus — rather than having the choice made
  for it. An earlier draft of this bullet banned `-0.00` outright; rendering the pattern against the
  reference implementation is what showed the grammar already had the answer, and that a global ban
  would have been a behavioural exception the oracle could no longer protect.
- **Trailing zeros** are padded to the pattern's minimum fraction digits and never trimmed: a price
  column jittering between `1.5` and `1.50` is hard to read down a page. `#.##` asks for the opposite
  and gets it — that is what `#` means, and it is why the pattern says which digits are required.
- **Grouping** applies to the integer part with the **pattern's** grouping sizes and the **locale's**
  separator — not the locale's grouping sizes. That is the layout-vs-symbols rule above, restated here
  because "grouping is locale-aware" is the half-true sentence that would produce the wrong engine.
- **An empty string or `undefined`** renders **empty**. A carrier that is *not* a number we recognise
  renders **as it came** — not `NaN`, not empty, and not a thrown error. These are deliberately
  different answers, and slice 1 already ships them this way
  (`value-format.ts`): a renderer is not the place to discover a bad value, and the raw text is the
  only thing that lets a reader or a support ticket see what actually arrived. An earlier draft of this
  bullet said "empty" for both and contradicted the merged code.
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
  /** True when every cell renders identically, so the column is not searchable (BYTES). */
  readonly opaque: boolean;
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
the resolved column so the pattern is parsed once and the `Intl` instances are built once — both are
expensive, and a streaming grid repaints cells per frame. Per cell the cost is one call through a
closure over an already-parsed pattern.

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
ticket quotes, a `{ "intl": { "notation": "compact" } }` column shown as `1.2M` would stop matching
`1234567`,
and a rounded price would
stop matching the exact figure in the source system. Matching only the raw carrier is the mirror
failure — the user cannot search for what is on their screen. Both, and the union is cheap because both
strings are produced by the same resolved formatter.

**When the runtime type contradicts the format, the type default wins — decided by type FAMILY, not
by parsing.** A virtual table's schema is derived and can change without a republish, so a format
compiled for one type can meet another at runtime. The client compares the resolved kind's **family** —
numeric (`INT64`, `FLOAT64`, `DECIMAL`) against temporal (`TIMESTAMP`) — with the family of the type
that actually arrived, and falls back to the type default when they differ, counting it. That
comparison reads only the schema; it never asks the pattern what it thinks it is, which is the one
question the pattern cannot answer honestly.

The family here is the one the DECLARED type names — numeric for `INT64`/`FLOAT64`/`DECIMAL`,
temporal for `TIMESTAMP`, or whatever `kind` states where the table is virtual (§6) — never one the
client infers by looking at the pattern.

**The family test is necessary but not sufficient**, and the gap is inside the numeric family. §6
forbids `scale`, `notation: "compact"` and `style: "unit"` on a `DECIMAL`, so a format published
against a `FLOAT64` column that a virtual table later retypes to `DECIMAL` passes the family check and
still violates a rule publish enforced. The client therefore re-applies §6's **format-vs-type
compatibility rules** against the arrived type — the same matrix, evaluated in the same place as the
family check — and falls back to the type default on any failure. The matrix is the contract; the
family comparison is only its cheapest clause.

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

**A pattern is locale-neutral LAYOUT over locale-aware SYMBOLS** (§2): `yyyy-MM-dd` puts the year
first in every locale, while `#,##0.00`'s separators, `¤`'s currency symbol and placement, and `MMMM`'s
month name all follow the viewer. The `Intl` path is locale-aware in both respects at once — that is
what `dateStyle` is *for*, and why a column wanting a fixed field order must use a pattern instead. A
format of either shape may pin a `timeZone` (`"UTC"` being the case that matters in this domain), and
a UTC-always rendering is written as `{ "pattern": "yyyy-MM-dd'T'HH:mm:ss'Z'", "timeZone": "UTC" }`
rather than being a named format that hides the choice.

Tests that assert locale-sensitive output must pin the **locale**; tests that assert any formatted
timestamp, default or declared, must pin the **time zone**.

There is deliberately **no app-wide locale setting** in this ADR. Doc 07's settings example shows an app
declaring a "Price format" setting, which suggests a user preference feeding column rendering; that is a
settings-to-format binding, it needs a story for which columns a preference applies to, and nothing asks
for it today.

### 6. Validation, and the oracle that keeps two languages honest

#### Publish owns what the document decides; reconcile owns what needs a schema

"At publish, where the column types are known" is true of a **source** table and false of a **virtual**
one: a virtual table's output column existence and type are deliberately deferred to pipeline
reconcile, because only the pipeline compiler holds the in-force stage schema. That is not a gap this
ADR discovered — it is an established project split, stated in `MetadataValidator.validateAggregateFns`
(#135): *"This layer owns everything decidable from the document alone."* Format validation divides on
exactly the same line, and `VirtualTablePipelineFactory.compile` is already the place that reports a
virtual table's output schema and performs its static type checks.

| check | publish (`MetadataValidator` + `FormatPattern`) | reconcile (`VirtualTablePipelineFactory.compile`) |
| --- | --- | --- |
| the pattern parses; the object shape is a legal union | ✅ always | |
| allow-list, field ranges, `currency`/`unit` required where §6 says | ✅ always | |
| resolve the grammar from the declared type | ✅ source columns | ✅ virtual columns¹ |
| format-vs-type compatibility | ✅ source columns | ✅ virtual columns |
| the type changed *after* both | — | — (§4's family fallback, on the client) |

So a format on a virtual-table-backed column gets the same two checks, one stage later, and fails the
reconcile the same way a bad aggregate does.

¹ …except the grammar, which cannot wait for reconcile: the CLIENT needs it to choose a parser, and it
has no reconcile stage to hear from. That is what makes `kind` **required** on a virtual-backed
formatted column rather than merely allowed — publish knows the table is virtual even when it does not
know the column's type, so it can demand the one thing nobody else can supply.

**What is NOT checked, stated rather than implied.** Whether a virtual-backed column's declared `kind`
*agrees with its compiled output type* is not verified anywhere in slice 3. It could be:
`VirtualTablePipelineFactory.compile` reports the output schema, but it receives a `VirtualTableSpec`
and input schemas — not view columns — so the check belongs one level up, at the root parser that
holds both the document and every compiled schema. That is a cross-module change in a different
module, and it is deferred to its own ticket.

The consequence is bounded and worth naming: a `kind` that contradicts the real derived type is caught
at RENDER, by the compatibility fallback, and the column shows its type default. So the failure mode is
a column that renders plainly instead of as asked — late, and visible to a viewer rather than to the
author, but never a wrong value. That is the difference between deferring a check and not having one.

**A source table's column types are guaranteed; the REF pointing at them is not, and that gap is new
work this ADR must do.** A source table must declare a non-empty `columns`, each carrying a `type` from
the known set — an absent or unrecognised type is already a publish error in
`MetadataValidator.validateSourceTable`. A **join's right table** is not a separate case either: it is
itself a source or a virtual table, resolving by the same rule recursively.

But a **view column's `ref` is not resolved against its bound table's schema at publish today at all**.
`validateChart` says so outright: _"Cartesian column-ref-to-schema checks (T9) remain deferred (grid
columns are unchecked too)"_. So "publish knows the column's type" is true of the **table** and not yet
true of the **view column** pointing at it — an earlier draft of this paragraph claimed there was no
third case, and there is: an unresolved ref.

This ADR therefore adds the narrow half of T9 it actually needs: **a view column that declares a
`format` must have a `ref` that resolves to a declared column of its bound table**, where that table is
a source table. Columns with no `format` are untouched — this is not T9 arriving by the back door, and
the general ref-checking work keeps its own ticket. It is stated as an addition rather than assumed,
because a publish-time type check whose premise is an unresolved ref validates nothing while looking
like it validates everything. **Both ends resolve the grammar from the DECLARED column type, in the document they both already
have.** No field is stamped onto the wire and no stage rewrites the document.

This replaces an earlier design in which the server stamped a `resolvedKind` onto every resolved
format. That was written to satisfy the first review's Critical — *never* pick the grammar from the
RUNTIME type, because `#,##0.00` is also a valid all-literal LDML pattern and a retyped column raises
no contradiction to detect. The Critical stands; the mechanism was heavier than it needed to be, and
building it revealed why:

- The declared type is in `tables[]`, which the client **already interprets and already keeps** —
  `TableModel.columns` carries `{ id, type }`, and `interpretView` receives the whole map. The gauge
  binding and the chart history source already resolve a declared column type at interpret time by
  exactly this route.
- So both ends compute the same answer from the same input by the same rule. That is not two
  implementations of a judgement — it is one rule over one document, which the shared vectors pin the
  way they pin everything else here.
- Stamping, by contrast, needed a document-rewriting stage that does not exist. `AppDefinition` holds
  "the canonical JSON document"; introducing a compile step would change what that means, and drag in
  the etag, the cache, and every comparison of one definition to another — a large change to avoid
  re-reading a field already in the payload.

**`kind` is the author's override, and it is required exactly where the type cannot be known.**

`kind` is `"number"` or `"time"` — an enum, not a flag. An earlier draft allowed only `"time"`, which
would have made a formatted **virtual** column impossible to declare as numeric and pushed the client
straight back to inferring a grammar from the pattern.

| the bound table is | `kind` | why |
| --- | --- | --- |
| a **source** table | optional, and legal only as `"time"` on an `INT64` column | the declared type answers it, so a `kind` agreeing with it is noise and one disagreeing with it is a contradiction — both refused. `INT64` is the single exception, because epoch micros in an integer column is a real thing and the type genuinely does not say |
| a **virtual** table | **required**, `"number"` or `"time"` | the output schema is derived, so nobody — publish, the client, or the author re-reading their own document — can infer the grammar. Requiring it is the alternative to guessing |

A `kind` that contradicts a known declared type is a publish error, not a preference: `kind: "time"`
on a `DECIMAL` asks for a grammar the values cannot satisfy.

The client applies the same table: declared type where it has one, `kind` where the table is virtual,
and the **type default** when neither answers — never a grammar inferred by trying to parse, which is
the one question a pattern cannot answer honestly.

**And it resolves it at INTERPRET time, carrying the answer on the column.** This is the load-bearing
half, and the easy thing to get wrong: today's client builds its formatter from the **runtime**
SUBSCRIBED type (`resolveFormatter(column.type, column.format)`), so merely widening that call to
accept date patterns would restore the exact defect the first review called Critical. The grammar is
chosen in `interpretView`, where the document's `tables[]` is in hand, and travels with the resolved
format. The runtime type keeps one job and only one: the **compatibility fallback** — if what arrives
disagrees with what was resolved, render the type default. A source column's declared type cannot
change without a republish, and `model-diff` already classifies a declared retype as breaking, so an
open panel badges for reload rather than silently changing grammar underneath itself.

**At publish**, then, for the part that is decidable from the document alone. A **pattern** is parsed by
`FormatPattern` in `webui-metadata` — ours, Java, **parse-only**: it accepts exactly the grammar §2
lists and rejects everything else, and it never renders. An **object** form is checked field by field:
every key on the allow-list (§2 — an unknown one is rejected here rather than thrown by a constructor at
render time), fraction digits 0..20 as `Intl` allows, an enumerated `signDisplay`/`notation`/`style`/
`roundingMode`, a valid IANA `timeZone`, and — for the `pattern` shape — `kind`, whose only legal value
is `"time"` and only on an `INT64` column (§6's table). `kind` is **on the allow-list**: it is a key the
ADR's own examples use, and a validator that did not list it would either reject those examples or wave
through an unlisted key.

`scale` is absent on a decimal column. And a **well-formed ISO-4217 `currency` is required** wherever a
currency is being rendered, which is two conditions, not one:

- the `pattern` shape, when the pattern contains `¤`; **and**
- the `intl` shape, when the options contain `style: "currency"` — which `Intl` itself requires and
  would otherwise throw for at render time, in a cell, on a viewer's screen.

The same rule covers `style: "unit"`, which requires a `unit`. The principle is that publish rejects
every option combination `Intl` would throw on, because the alternative is discovering it per cell:
checking only the `¤` half would have left the `intl` path to fail at the constructor.

That `currency` requirement is not bureaucracy. A `¤` with no code resolves against the **viewer's**
locale, so the same USD amount changes identity — and, in a currency with no minor unit, changes
*value* — as the reader's locale changes:

```
pattern ¤#,##0.00, value 1234.5678
  no currency code          with currency: "USD"
    en_US  $1,234.57          en_US  $1,234.57
    de_DE  €1.234,57          de_DE  $1.234,57
    ja_JP  ￥1,235            ja_JP  $1,234.57
```

`€1.234,57` is a different amount of money, and `￥1,235` has silently overridden the pattern's two
fraction digits because JPY has none. A price column that renders a different currency per viewer is
the worst defect this ADR could ship, so the code is required at publish rather than defaulted. And the grammar is the one the column's
type selects:

| column type | `format` string is | object form |
|---|---|---|
| `INT64` | a **number** pattern | any; `kind: "time"` switches it to a date pattern¹ |
| `FLOAT64`, `DECIMAL` | a **number** pattern | number/currency keys only |
| `TIMESTAMP` | a **date** pattern | date keys only |
| `STRING`, `ENUM`, `BOOL` | ❌ rejected | ❌ rejected |
| `BYTES` | ❌ rejected² | ❌ rejected² |

¹ An `INT64` carrying epoch microseconds is the one honest reason to point a time format at a
non-timestamp column: a virtual table's derived schema can widen a timestamp to an integer. `kind` is
the one field the object form keeps from the rejected design, and it exists solely for this: the bare
string never needs it, because for every other type the column already says which grammar applies.
Guessing the grammar from the pattern's characters was considered and refused — `E` is a valid symbol
in both — and a rule that reads a string to decide how to read it is the drift this ADR is trying to
avoid.

² A `BYTES` value is not text; a column with no displayable value has no format worth choosing.

Two rules that follow from §3 rather than from taste:

- **`scale` and `%`/`‰` are rejected on a `DECIMAL` under the `Intl` path**, allowed under the pattern
  path. The pattern path rescales by moving the decimal point in the string (§3, step 1) and stays
  exact; the `Intl` path would have to multiply, which is the operation §3 exists to prevent.
- **`notation: "compact"` and `style: "unit"` are rejected on a `DECIMAL`.** Both make a value inexact
  by dividing by a magnitude the reader must infer, and a `DECIMAL` is a value someone chose to keep
  exact. A column that wants a compact summary of an exact value wants a derived column, computed where
  the value still is exact. Rounding to a stated place is different and stays allowed: that is what the
  reader asked for.

#### The oracle

`FormatPattern` accepting a pattern the client renders differently is a two-gate drift, and the shape of
that failure is specific: **`java.text.DecimalFormat` does not implement `@` or `*` and does not reject
them either** — it reads them as literal affix text. Measured:

```
new DecimalFormat("@@@").format(1234.5678)           → @@@1235      not 3 significant digits
new DecimalFormat("*_#,##0.00").format(1234.5678)    → *_1,234.57   not pad-to-width
```

A validator built on the JDK would therefore *agree* with a wrong meaning — a check that cannot fail,
looking exactly like a check that passes. So the JDK is not the reference. **ICU4J is**, at **test scope
only**:

```
metadata/vectors/format/{decimal,date}.json
  { pattern, value, locale, roundingMode, expect }
     │
     ├─ Java  FormatVectorTest      ICU4J renders it          == expect
     │                              FormatPattern accepts it
     └─ TS    format-vectors.test   our engine renders it     == expect
```

Three independent parties, one fixture. Our TypeScript engine and our Java validator are each measured
against ICU rather than against each other, which two hand-written halves agreeing with each other
could not be.

**What that does and does not buy, stated precisely**, because "measured against ICU" is easy to
over-read: the vectors catch drift **on the rows they cover**, and nowhere else. A hand-written Java
acceptor can still accept a pattern no vector exercises and that the TS engine renders wrongly — the
oracle raises the floor, it does not close the space. Two obligations follow, and they are gates rather
than aspirations:

- **Feature coverage is asserted, not hoped for.** Every construct in §2's pattern table — each affix
  form, the negative subpattern, `%`, `‰`, `¤`, the rounding increment, `E`, `@`, `*`, secondary
  grouping, and each `#`-vs-`0` digit rule — carries at least one vector, and a test walks the table
  to prove none is unrepresented. A grammar feature with no vector is a feature with no oracle.
- **The oracle must be configured to OUR defaults, not ICU's.** ICU and the JDK default to half-even;
  §2 defaults to `halfExpand`. A vector row that omits `roundingMode` must therefore have
  `RoundingMode.HALF_UP` forced on the oracle, or the fixture silently pins half-even and every
  tie-breaking row becomes wrong in a way that looks like agreement.

Test scope keeps ICU4J out of the product: `pom.xml`'s comment records that the licence-check profile
excludes test and provided scope, so the ~14 MB jar needs no runtime dependency and no allowlist entry.
The cost is that `FormatPattern` is hand-written; the oracle is what makes that safe, and the
**rejection** direction is pinned as deliberately as the acceptance one — a vector file of patterns
ICU4J refuses, which `FormatPattern` must refuse too.

**Two places the oracle cannot follow us**, both named here rather than rediscovered when a Java test
skips rows in silence. CLAUDE.md allows a fixture to pin a narrower contract on one side; these are
those cases, and each vector row carries an explicit `oracle: false`.

- `halfCeil` and `halfFloor` have no `java.math.RoundingMode`.
- **Sub-millisecond date fields.** ICU4J formats a `java.util.Date`, which is millisecond-precision, so
  it renders `HH:mm:ss.SSSSSS` by **zero-padding the milliseconds**:

  ```
  carrier 1757520220197231 (epoch micros), UTC
    ICU4J   HH:mm:ss.SSSSSS  →  16:03:40.197000   ← the last three digits are invented
    ours                     →  16:03:40.197231   ← read from the carrier
  ```

  This one is a **trap, not merely a gap**: a vector generated by asking the oracle for the expected
  value would pin `.197000`, and a correct implementation would then fail its own test. `S` beyond
  three places is therefore authored by hand and marked `oracle: false`, and a test asserts that no
  `oracle: true` row contains more than `SSS` — because the failure mode here is a plausible-looking
  fixture, not a crash.

#### The narrower grammar, considered and rejected

The design gate pressed the obvious counter-argument, and it deserves recording because it is a good
one: the case against a JDK validator is **circular**. `java.text.DecimalFormat` is unsuitable *only
because* this ADR widened the grammar to include `@` and `*`. Drop those two and the JDK is both
validator and oracle — no hand-written `FormatPattern`, no ICU4J at any scope, and a validator that
cannot drift from the oracle because they are the same object. That is a materially stronger
engineering position than the one adopted here.

Its factual premise is confirmed, not waved away. Significant digits really are reachable through the
`intl` path, exactly:

```
ICU4J  @@@                        → 1230       Intl  maximumSignificantDigits: 3  → 1230
ICU4J  @@##  on 0.0012345         → 0.001235   Intl  minSig 2 / maxSig 4          → 0.001235
```

It is rejected anyway, deliberately, on the ground the pattern decision was made on in the first place:
the bare string is the **authoring surface**, and its value is that an author writes one familiar
pattern for the whole job. Pushing `@` into a nested object re-introduces exactly the two-shapes-for-one-
intent split that §2 exists to remove, and does it for the feature an author is most likely to reach for
after fraction digits. A grammar trimmed to what the validator finds convenient is a grammar chosen
backwards — the language should be the one the author already knows, and the validator should meet it.

What the rejection costs is not hedged: `FormatPattern` is ours to get right, and ICU4J is a test-scope
dependency this project would not otherwise carry. §6's coverage assertion and forced-default rules
above are the mitigation, and they are gates rather than intentions precisely because this trade was
taken with its eyes open.

**The client gates on the document's version too.** A `format` in a **pre-1.13** document is ignored
entirely, not merely unparseable: the FIELD is older than the grammar — it was parsed and carried and
read by nobody for several minors — so a 1.12 document may well hold a value that meant something else
(`"price"`, `"compactInt"`, the named formats §2 records as considered and not adopted). Interpreting
one as an ICU pattern is a different answer to a question nobody asked. Publish rejects such a document
outright; the client has no publish step, so it needs the rule of its own.

**On the client**, which has no publish step and can meet a document from a newer minor or a schema that
changed under it: an unparseable pattern, an unknown key, an out-of-range field or an incompatible
runtime type all fall back to the **type default**. Never the raw carrier — a document the client only
partly understands should degrade to correct-and-plain, not to the noise this ADR exists to remove.

## Consequences

**Positive.** The reported defect closes without metadata for the type half, and a schema field that
already exists starts meaning something. One implementation across every surface that turns a value into
text, so those cannot drift. Decimal precision survives rendering, which today it would not.

**Negative.** Two rendering engines behind one field: a hand-written pattern formatter and an `Intl`
pass-through, chosen by the presence of a `pattern` key. The pattern formatter is the largest piece of
arithmetic this project has written for presentation, and §6's oracle exists because a rounding bug in
it would be quiet and wrong rather than loud. Quick search matching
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

- [system/07-metadata-schema.md](../system/07-metadata-schema.md) — also **`kind`**, required on a
  virtual-backed formatted column and legal as an `INT64` override, and the narrow ref-resolution rule
  for formatted columns (§6). Then `format` becomes real: the named
  pattern grammars, the object form, the type defaults, and the `metadataVersion` history. Its
  `"format": "compactInt"` and `"format": "price"` examples are **named formats that this ADR does not
  adopt** and must be rewritten — to `{ "intl": { "notation": "compact" } }` and `"#,##0.00"` — or they
  document a
  field value publish will reject.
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
2. **The number pattern.** The TS decimal-pattern engine (§3's nine steps), `FormatPattern` in
   `webui-metadata`, ICU4J at test scope, and `metadata/vectors/format/decimal.json` driven from both
   sides. metadataVersion **1.13**, the object form's number keys, and the **narrow ref resolution**
   (§6) — without which the publish-time type check has no premise.

   **Grammar selection moves to slice 3, with the second grammar**, and the reason is this ADR's own
   standard rather than convenience. Until the date grammar exists there is exactly one grammar and
   nothing to disambiguate: no test could distinguish a correct selection from a constant. That is the
   "check that cannot fail" shape this document keeps catching elsewhere. What slice 2 must not do
   meanwhile is let the ambiguity in by the back door, so it doesn't: a `format` is rejected at publish
   on any non-numeric column, `kind`/`timeZone`/`intl` are refused **by name**, and the client degrades
   a pattern meeting a non-numeric runtime type to the type default. Slice 3 adds the selection at the
   moment it becomes load-bearing, and widens all of those rules to admit `timestamp`. Demoable: `cpuPercent` declares
   `0.0'%'` and demo-system's byte columns get grouping.
3. **The date pattern.** LDML field symbols assembled from `Intl.DateTimeFormat(...).formatToParts()`,
   the microsecond fields `S`…`SSSSSS` read from the carrier, `timeZone`, and
   `metadata/vectors/format/date.json`. `startTime` declares `yyyy-MM-dd HH:mm:ss`. The grammar
   selection above lands here too, because this is the slice that gives it a second grammar to
   choose between — and with it `kind`, `timeZone`, and `format` on a `timestamp` column, all three
   of which slice 2 refuses by name.

   **Three fixtures, and the third is the one that matters.**
   `date.json` pins rendering, `date-rejects.json` pins the grammar's boundary — not optional here,
   because this grammar deliberately refuses symbols ICU accepts, and a strictness nothing pins is a
   strictness nobody can tell from a bug. But render vectors alone cannot catch the failure this
   design exists to prevent: choosing the DATE grammar for `#,##0.00` renders literal text and
   renders it identically on both sides. So `grammar.json` pins the **selection rule** itself —
   table kind, declared column type, the view column's `ref`/`format`/`kind`, and the expected
   outcome as *accept/reject plus the resolved grammar* — driven by the Java validator and the TS
   interpreter alike.
4. **The `Intl` path and the rest of validation.** The object form without a `pattern` (compact
   notation, units, `dateStyle`), the allow-list check, the type-compatibility matrix, `scale`/compact
   rejection on a decimal, and the client's degrade-to-default. Pinned by
   `metadata/vectors/format/intl.json`, which is mostly the allow-list and the value sets — and the
   reason is that **`Intl` raises at CONSTRUCTION**, in the browser, while painting a cell, for a bad
   option, a bad value, or a combination where each key is legal and the pair is not. Publish is the
   last place an author can still be told.

   Both ends apply those value rules, which is one rule written twice — the drift this project's
   vectors exist to catch, and accepted here for the reason the slice-3 review established: a client
   MORE permissive than publish renders a document the server would refuse, as something nobody
   asked for. `Intl` itself cannot be the check — it accepts `currency: "ZZZ"` and renders
   `ZZZ 1.00`, because it validates the shape of a code and not its existence.

Three and four are separable because the number pattern is the piece with the arithmetic risk: it gets
its own slice, its own vectors and its own review rather than arriving alongside two other grammars.

## Testing

Each fails when the property is removed, rather than restating it:

1. A `timestamp` column renders as a date-time **with no `format` declared** — the defect as reported.
2. A `decimal` carrier with more precision than a double can hold formats to two places **exactly**,
   asserted on the digits. The mutation that catches it is the obvious implementation:
   `Number(value).toFixed(2)`.
3. Decimal edge cases, each its own case because each is a different rule: `0.995`→`1.00` (half-up
   with carry into the integer part), `-0.004`→`0.00` (never `-0.00`), `1.5`→`1.50` (padding),
   `1E+10`→`10000000000` (exponent expansion, **at the type default as well as under a format**),
   `""` and `undefined` → **empty**, and an unrecognised carrier → **itself, unchanged**. Those last
   two are deliberately different answers and are asserted separately; an earlier draft of this list
   pinned "empty" for both and would have re-broken the behaviour slice 1 ships.
3a. `raw` is the carrier verbatim for a decimal while `text` shows it expanded — asserted on the same
   `1E+10` value, since it is the one case where the two deliberately differ.
4. `scale` on a decimal column is rejected at publish; on a float column it is applied.
5. The value a cell shows, the value the clipboard receives, and the value the record view shows are the
   **same string** for a formatted column — one assertion per surface, because a formatter wired into
   one of them is the shape this ADR exists to prevent.
6. Quick search matches **both** the formatted text and the raw carrier: a
   `{"intl":{"notation":"compact"}}`
   column shown as `1.2M` matches `1.2M` and `1234567`, and asserting only one of those passes against
   half the rule.
7. An unparseable pattern, and a date pattern meeting a runtime `string` column, both fall back to the
   **type default** — not to the raw carrier, and not to an error.
8. The formatter is constructed **once per column**, not per cell: asserted by counting constructions
   across a render of many rows, since this is a performance property no output can reveal.
9. The formatter is **rebuilt** when a live metadata update changes a column's format, and when a
   re-subscribe brings a schema whose type for that column changed — the lifetime rule, which a test
   that only ever renders one schema cannot see.

Added by the pattern decision, and each aimed at a way this specific design fails quietly:

10. **The oracle actually runs.** `FormatVectorTest` asserts the vector file it loaded was non-empty and
    that it rendered every row — a vector file the Java side silently skips is indistinguishable from a
    vector file that passes, and §6's entire safety argument rests on it not being skipped. The
    `halfCeil`/`halfFloor` rows are the intended exception and are asserted to be *exactly* the rows the
    Java side declines.
11. **The rejection direction is pinned**, not just acceptance: a corpus of patterns ICU4J refuses, each
    of which `FormatPattern` must also refuse. A validator that accepts everything passes every
    acceptance test ever written.
12. **`@@@` and `*_#,##0.00` render as significant digits and padding**, not as literal `@@@`/`*_`
    prefixes. These two are called out by name because they are the patterns a JDK-based validator reads
    as literals (§6), so they are where a future "simplification" back onto `java.text` would land.
13. **`#,##0.00;(#,##0.00)` on a negative value renders parentheses and NO minus sign**, and the same
    pattern on a positive value renders neither. A negative subpattern applied additively rather than
    as a replacement passes the negative case alone.
14. **The same pattern under `de-DE` swaps both separators** — the property that makes a pattern
    locale-correct. A test in `en-US` only cannot tell a symbol placeholder from a literal, which is the
    misunderstanding this design was challenged on.
14a. **Under a non-Latin numbering system the DIGITS change too** (`hi-IN-u-nu-deva` → `१,२३४,५६७.८९`).
    An implementation that substitutes separators but emits `0`-`9` passes item 14 and fails only this
    one, which is why it is separate.
14b. **A pattern's grouping survives a locale with different default grouping**: `#,##0` on `12345678`
    under `en-IN` is `12,345,678`, not the locale's `1,23,45,678`. This is the layout-vs-symbols rule
    (§3), and it is the one place the pattern path and the `Intl` path deliberately disagree — asserted
    so the disagreement is a decision on record rather than a bug report.
15. **`HH:mm:ss.SSSSSS` renders six digits** of the microsecond carrier. A `Date`-based implementation
    passes every test above and truncates this one to milliseconds.
