# ADR-0055 — Forms: rules on command params the server enforces, sections, `onSuccess`, editing a row

**Status**: Accepted (#281), 2026-11-19; implemented on the same branch (see *Implementation notes*). Design gate: stand-in round 1 CHANGES REQUESTED (1 Blocker,
5 Major), round 2 CHANGES REQUESTED (1 Major), round 3 ALL CLEAR; Codex round 1 CHANGES REQUESTED (5 Major, 2 Minor), round 2 CHANGES REQUESTED (2 Major, 2 Minor), revised; stand-in round 5 ALL CLEAR; Codex round 3 CHANGES REQUESTED (2 Major, 1 Minor), revised; stand-in round 6 CHANGES REQUESTED (1 Major: the window is not dev-only), round 7 and 8 CHANGES REQUESTED on a client-side hold (D11), which was then withdrawn in favour of #366 (product owner); round 9 ALL CLEAR; Codex round 4 CHANGES REQUESTED (1 Major on a test's ordering, 1 Minor on doc 07), fixed without a re-run (not substantive).
**Issue**: [#281](https://gitlab.com/soliscode/soliscode-webui/-/issues/281) (doc 16 §Forms)
**Feature spec**: [features/forms.md](../features/forms.md) (T6, T8, T9, T12, T16)

**Amends**
- [features/forms.md](../features/forms.md) T6: cross-field rules move from the form **view's** config
  to the command's **params**, and the server enforces them.
- [ADR-0019](adr-0019-actions-framework.md) B5b-2: the action-expression subset gains a **Java
  evaluator**, so evaluation is no longer client-side only; `metadata/vectors/expr/` becomes two-sided.
- [ADR-0033](adr-0033-view-parameters-and-record-views.md): view `params` become valid on a `form`
  view, under the record view's one-row rules.

## Context

doc 16 §Forms lists four things the first public release needs from forms: sections and columns (T12),
cross-field rules (T6), editing an existing row, and `onSuccess` read from metadata (T8). The product
owner settled two choices on 2026-11-19: rules live on the **command**, enforced by the server, and a
form editing a row **loads once and shows a notice** when the row changes underneath it.

### Facts

Each is the command or file that shows it.

1. **CommandForm has three call sites**: the `form` view (`form-view.tsx:38`, `:51`) and the action
   parameter dialog (`app-shell.tsx:278`, `onSuccess="close"`). Three other call sites submit without
   a form (`grep -rn "tracker.submit" client/packages`, non-test, less the form's own
   `command-form.tsx:256`): `submit-invoke.ts:91` (`mode: "submit"` actions, toggles, dropdowns via
   `choice-invoke.ts`, pack view `commands` via `pack-commands.ts`), `bulk-invoke.ts:218`
   (`bulk: "per-row"`), and `table-view.ts:552` (a grid inline edit, tables.md T14).
2. **`onSuccess` is a CommandForm prop** (`command-form.tsx`, default `keep`), never read from metadata:
   `mountFormView` passes neither it nor `onClose`. `PanelHost` has no close (`panel-host.ts`; its one
   lifecycle request is `requestReload`, :78).
3. **The server validates each param alone** (`ParamValidator.validate`, called per declared param by
   `CommandRouter.validate`, `CommandRouter.java:392`), against the typed carriers `Long` (int64,
   timestamp), `Double`, `BigDecimal`, `String` (string, enum), `Boolean` and `List`. It is the only
   check of a param's type, finiteness, enum and bounds, and the SPI tells a plugin its params are
   "already schema-validated by the host" (`CommandRequest.java:17`). Validation runs before
   `route()`, which fingerprints the frame, audits and hands off (`CommandRouter.java:188-216`).
4. **The server has an action-expression parser and no evaluator.** `ExprParser` (webui-expr) checks,
   trims and reports roots and members (`rootsOf`, `membersOf`); it builds no tree. Its bounds (2000
   characters, depth 256) match the TS parser's (`parse.ts:24-25`). `webui-command` depends on
   `webui-metadata`, which depends on `webui-expr` (the poms). `ExprVectorTest`'s javadoc says the
   vectors' value and bool expectations are client-only.
5. **The TS evaluator** (`@soliscode/expr` `evaluate.ts`): JS numbers, strings, booleans, null, lists,
   records. A missing own key reads as `undefined`, which is not `== null`. `__proto__`, `constructor`
   and `prototype` read as missing **even as own keys** (`FORBIDDEN_KEYS`, :40-45); a param id may be
   `constructor` (`MetadataValidator.ID`, :36). A record indexed by a number converts the index with
   `String(n)`. Equality is `===` (`0 == -0`, `NaN != NaN`), and `in` on a list uses that equality.
6. **`ExprParser.membersOf(src, root)` is `Optional.empty()`** exactly when some use of `root` is not
   `root.<ident>` (`metadata/vectors/expr-roots/roots.json`); an empty set means `root` is not read.
   ADR-0048's pack `commands` uses it to admit only `intent.<declared param>`.
7. **The client's wire values** (`CommandValue`, `connection/status.ts:460`) are `bigint` for int64
   and timestamp (epoch **microseconds**), a string for decimal, a number for float64. The decimal form
   pattern admits `"-0"` (`field-contract.ts`, `DECIMAL_RE`). `fromCommandValue` (`field-contract.ts`)
   is the one wire-to-form converter (timestamp micros → millis; an unsafe int64 → a digit string).
8. **Row cells are not exact.** The worker decodes a row's `int64Value` and `timestampMicros` with
   `Number(...)` (`worker-core.ts`, `decodeFieldValue`), so a cell past 2^53 is rounded; a decimal cell
   is its string. A row's `key` is a string. This is what a record view reads.
9. **A record view's one-row rules** (doc 07 §View parameters): the bound table has a non-empty key,
   every key column is scoped by exactly one param, a record view consumes only with `parameter`.
   `mountRecordView` (`record-view.ts`) implements unset, loading, found, not-found and refused, the
   generation guard, the param controls, persisted params in `viewState`, and `requestReload` on a
   terminal stale reject (:440-442).
10. **Only form-less senders notify.** Their failures reach `notificationRef.current?.center.raise`
    (`app-shell.tsx:3138-3143`); `CommandForm` reports inline only and unsubscribes on unmount
    (`command-form.tsx:204`), so forms.md T9's "rejects also log to the notification panel" is not
    built for forms.
11. **Re-adoption.** `readopt` re-renders the new command and ignores the rest of `nextView`
    (`form-view.tsx:46-53`); `model-diff.ts:252` classifies any view-config change as `additive`.
12. **The current metadata minor is 1.33** (`KNOWN_METADATA_VERSIONS`, `MetadataValidator.java:88-91`).

## Decision

### D1. Rules are declared on a command param

Each entry of `commands[].params[]` may declare, from metadataVersion **1.34**:

```json
{ "id": "limitPrice", "type": "decimal", "required": true,
  "visibleWhen": "params.orderType == 'LIMIT'" },
{ "id": "stopPrice",  "type": "decimal",
  "requiredWhen": "params.orderType == 'STOP'", "visibleWhen": "params.orderType != 'MARKET'" },
{ "id": "tif",        "type": "enum", "values": ["DAY", "GTC"],
  "enabledWhen": "params.orderType != 'MARKET'" }
```

- An expression reads one root, `params`, and only as `params.<id>` of a param **of the same command**
  (fact 6). Indexing a list value (`params.legs[0]`) and the builtins are allowed.
- **`visibleWhen`** false: the param is **hidden**. The form does not show, validate or send it; the
  server does not require it and **strips** a value sent for it (D2). `required: true` therefore
  means *required while visible*.
- **`requiredWhen`** true: the param is required, exactly as `required: true` is. A param may not
  declare both.
- **`enabledWhen`** false: the field is read-only. Its value is still validated and sent. Presentation
  only; the server never reads it. A read-only field whose value is invalid or missing shows its error
  and keeps submit disabled: the author's rules disagree, and the form says so rather than sending.
- Every surface that renders the command applies them: the form view and the action dialog (fact 1).
  The form-less senders are checked by the server only; publish does **not** require a `requiredWhen`
  param to be bound at a toggle, dropdown or pack mapping (`ActionControls`, `ViewCommandMappings`),
  since whether it is required depends on values those checks cannot see. Their existing rule that a
  `required: true` param is bound is unchanged, whatever its `visibleWhen`.

**Why on the command, not the view.** "A limit order needs a price" is a property of the command. On the
view it would be advisory, and the dialog and every form-less sender would skip it.

### D2. One evaluation, defined over the values that are sent

A param's **rule value** is its wire value as an expression value: int64 and timestamp as a number
(timestamp in epoch microseconds), decimal as the number nearest its digits, float64, string, enum and
bool as themselves, a list element by element; **every zero is +0** (a `"-0"` decimal is −0 in JS and
+0 from `BigDecimal.doubleValue`). An absent param is an **absent key**, so presence is
`has(params.x)`; `params.x == null` is false for an absent param, as in every other expression (fact
5). `Number(text)` and `BigDecimal.doubleValue()` / `(double) long` both round to nearest (JDK 19+), so
the two sides agree; past 2^53 a rule compares a rounded value, while the bound checks stay exact.

**A shape gate comes first.** Before any rule reads a value, every present **declared** param must have
its declared carrier: a scalar of the param's type, or, for a `list` param, a flat list whose elements
are scalars of its `items` type (the wire allows nested lists, `types.proto:38`, and `FieldValues`
decodes them recursively). A param that fails rejects the frame with the validator's own type message
(*"must be of type …"*, *"must be a list"*), before rules and without a handoff, auditing the frame as
received (redacted), like an exhaustion. This holds for a param that would be hidden too: the gate
runs before visibility is known, and a hidden value of the wrong carrier is a malformed frame, not a
value to strip. The form never sends one, so the client has no twin. With the gate, every value a rule
reads is a scalar or a flat list of scalars, which is what D3's bound assumes. The regression case in
the Java router test (server-only by construction) is ordering-sensitive: a nested list in a visible
param, read by an earlier rule that would exhaust the budget and by an equality rule, must reject
with the **carrier** error (*"must be a list"* / *"must be of type …"*), not the exhaustion or an item
error, and with no handoff; moving the gate after rule evaluation turns it red (the mutation is run).

Visibility is evaluated first, in **dependency order**: a param's `visibleWhen` sees only params
already decided, and a **hidden param reads as absent** to every later rule. Publish refuses a cycle
among `visibleWhen` dependencies (a self-reference included), so the order exists; ties go to
declaration order. `requiredWhen` is then evaluated over the visible values. A rule that fails at
runtime is **false** (an exhausted budget is not a failure but a rejection, D3), as an action guard is: a broken `visibleWhen` hides, a broken `requiredWhen` does
not require.

- **Client**: over the values the form would send, on every change (an invalid value is absent). For
  a field holding a loaded value (D7), that is the held `CommandValue`, which both the rules and the
  field's own validation read.
- **Server**, as the first step of param validation (after the unknown-command, rate-limit and role
  checks, `CommandRouter.submit`): evaluate over the received params; **remove every hidden param**
  from the frame; then run every visible declared param's `ParamValidator` with `required` replaced by
  its effective requiredness. From that step on, the stripped frame is the only frame: the validation
  reject's audit (`rejectImmediate`), the fingerprint, the duplicate and in-flight-limit rejects, the
  submission audit and the handoff all take it. The rejects before it audit as today: the unknown-command reject
  audits no params, and the rate-limit and role rejects the (redacted) frame as received, since they never evaluate a rule (the command is unknown, or the caller may not run it).
  Stripping changes nothing a servicer receives today: no document below 1.34 declares a rule.
- **What the guarantee covers.** Every **declared** param a servicer sees has passed its validator, so
  the SPI's "already schema-validated" holds for declared params whichever surface sent the command. An
  **undeclared** id still passes through unvalidated, as it does today (`FieldValues.toFieldMap` decodes
  the whole map, `SwpEndpoint.java:410`, and validation iterates declared params only); this ADR does
  not change that, and [#367](https://gitlab.com/soliscode/soliscode-webui/-/issues/367) decides it for every command.

**Rule parity, not acceptance parity.** The two sides evaluate every rule identically over the same
wire values. Whether a frame is **accepted** can still differ, by the existing, documented asymmetry of
the per-param checks: the client skips a bound it cannot read exactly (doc 07 §Commands, #320), so it
may send a value the server refuses. The server is authoritative, and the rejection maps onto the field
(T5). Rules add no new asymmetry: in a frame whose visible params all pass both sides' checks, the
client's "invalid is absent" and the server's "as received" read the same values.

### D3. A Java evaluator twin, pinned by two shared vectors

`webui-expr` gains `Expr` (a parse to an immutable tree over `ExprParser`'s grammar and bounds) and
`Expr.bool(ctx)`, porting `evaluate.ts` arm for arm:
- reads are own-key, with `FORBIDDEN_KEYS` mirrored; `undefined` is a sentinel distinct from `null`;
- `has`, `size` (UTF-16 units), short-circuit `&&`/`||`;
- `==` is primitive double equality on numbers, and `in` on a list uses that same `equals`, never
  `List.contains`/`Double.equals` (which split `-0`/`0` and join `NaN`/`NaN`);
- IEEE arithmetic and Java `%` (equal to JS's), string `<` by UTF-16 code unit (`compareTo`).

The one narrower contract (CLAUDE.md): a record indexed by a non-string throws on the Java side,
since `String(n)` would need JS number formatting. D1's members rule makes that unreachable from a
command rule (`params` is the only record and is only read as `params.<id>`); those vector cases are
marked client-only. Publish also refuses a rule reading `params.__proto__`, `params.constructor` or
`params.prototype` (D4), so a param so named cannot carry a rule that each side reads differently.
Recursion depth is bounded by the tree's depth, which is at most the source length (2000): the parser's
depth counter bounds nested groups, lists and operator levels, but a unary chain (`!!!…`) recurses
outside it. Both evaluators recurse on that depth; a 1996-deep `!` chain (`!…!true`, exactly 2000 characters; measured to parse and evaluate in TS) is a shared vector that both
evaluate (JS's and the JVM's default stacks hold it with margin).

**An evaluation budget.** Depth does not bound the size of what is computed: the values are untrusted
(a string param is as long as the frame allows, 1 MiB by default, `SessionLimits.java:40`), and a rule
concatenating `params.note` 200 times would build 100 MiB from a 512 KiB value, while `in` over two
long strings is quadratic in Java's `String.contains`. Both evaluators therefore enforce one shared
budget **when evaluating a command-param rule** (an evaluation mode, `compile(src, { budget: true })`
in TS and its Java twin); action guards and binds are evaluated exactly as before. An exhausted budget
is a distinct outcome, not a runtime error:
- reading a string value longer than **4096** UTF-16 units, or a list longer than **4096** elements or
  holding such a string, through `params.<id>` exhausts the budget, as does any `+` whose string result would exceed 4096;
- with every string and list at most 4096, each operator is at most O(4096²) (`in` on strings) and a
  tree has at most 2000 nodes, each evaluated at most once (no operator re-evaluates a subtree), so a
  rule's work is bounded by construction, with no step counter to keep in step;
- **exhaustion rejects** the frame. The field error *"is too large to evaluate a rule"* goes on each
  param whose oversized value was read, or, for a `+` crossing the cap from values within it, on every
  param the exhausting rule read with a present value. Those are always visible fields: a hidden param
  reads as absent, so its value is never read. The server rejects before any validator runs and
  without a handoff, auditing the frame as received (redacted), like the earlier rejects, since the
  strip is not complete; the form shows the same errors and keeps submit disabled. It is never read
  as false, since a false `requiredWhen` would let an oversized value switch a requirement off.
- `has(params.note)` reads presence, not the value, so it never exhausts. Evaluation order decides
  which of a runtime error and an exhaustion comes first (`(1 - 'a') || params.note == 'x'` is a
  runtime error, before the read).
Pinned by hostile-input cases in `rules.json` (a 4097-unit string read, a concatenation crossing the
cap, a 4097-element list, the attribution of each error, `has` on an oversized value, the ordering
case); `expressions.json` gains the budget-mode cases too, run in that mode. The server path is
measured at implementation through `CommandRouter.submit` on the worst authorable shapes at the cap:
the 200-way concatenation, and a 2000-character rule of about 100 `in`s over 4096-unit params (about
4×10⁸ character comparisons, bounded because rules are trusted metadata).

**Vectors.**
- `metadata/vectors/expr/expressions.json`: its `value` and `bool` cases run on both sides (a new Java
  `ExprEvalVectorTest`; `ExprVectorTest`'s javadoc updated). New cases: an own `constructor` key in the
  context, `-0 in [0]`, `(0/0) in [0/0]`.
- `metadata/vectors/command-rules/rules.json` (new), pinning D2's algorithm. Each case: a command's
  `params` declaration, typed **wire** params (`{ "t": "decimal", "v": "-0" }` as `CommandValue`
  spells it), and the expected `visible`, `required`, `sent` (the stripped param ids), `enabled`
  (client-only), and the outcome: `accepted`, or the `fieldErrors` ids. The outcome runs on both
  sides. A case for the #320 skipped-bound asymmetry instead carries **two** outcomes, `client` and
  `server` (`{ "client": "accepted", "server": { "fieldErrors": ["qty"] } }`), and each side asserts
  its own, so the asymmetry is pinned in both directions rather than skipped on one. A case pairs a hidden value with an invalid visible one, so the
  validation reject's audit is checked to hold the stripped frame (Java). Runners: Java `CommandRulesVectorTest` (webui-command, through the compiled
  catalog and `CommandRouter`'s validation) and TS `command-rules.vectors.test.ts` (components). The
  publish refusals live in the existing `metadata/vectors/command-compile/cases.json`, which runs every
  case against both gates (publish and the catalog compile) already.

### D4. Publish rules for D1

From 1.34, `CommandRules` (the one copy publish and `CommandCatalog.compile` share) refuses:
- a rule key below 1.34 (*"requires metadataVersion 1.34"*), or a value that is not a string;
- a rule that does not parse, reads any root but `params`, reads `params` other than as
  `params.<id>`, names an id that is not a param of the command, or names `__proto__`,
  `constructor` or `prototype`;
- `required: true` together with `requiredWhen`;
- a cycle among `visibleWhen` dependencies.

A blank rule is absent, as a blank action guard is. No static type check: the grammar has none, and a
rule comparing an enum to a value outside its `values` is a follow-up issue.

### D5. Sections and columns

A form view's `config.layout` (1.34):

```json
"layout": { "sections": [
  { "title": "Instrument", "columns": 2, "fields": ["symbol", "side"] },
  { "title": "Pricing",    "columns": 2, "fields": ["orderType", "limitPrice", "stopPrice", "tif"] }
] }
```

`sections` is a non-empty array; each has an optional `title`, `columns` 1..4 (default 1), and a
non-empty `fields`. The command is the one the view names (`config.command`, then the top-level
`command`, doc 07). Publish refuses an unknown key, an id that is not a param of that command, an id
placed twice, and a param **left out**: hiding a field is `visibleWhen`'s job, and an unplaced
required param would make the form unsubmittable. Fields flow left to right in the section's grid; a
`list` param spans the row. Without `layout`, one column in declaration order, as today. A hidden
field leaves no gap. The action dialog has no view, so it always uses the default.

### D6. `onSuccess` from the view

A form view's `config.onSuccess` is `keep` (default), `reset` or `close` (1.34). `close` closes the
panel: `PanelHost` gains `requestClose()`, routed to the layout controller's `closePanel(id)`
(`layout-controller.ts:61`), and the user reopens it as any panel is reopened (the panel catalog's Add Panel, doc 07, or an `openPanel`
action). Publish refuses `close` on a form
that is not its panel's only view, since closing would take the other views with it. The action dialog
keeps its fixed `close`. Publish refuses any other value.

### D7. A form that edits a row

A form view may declare a `table`, view `params` and `config.load` (1.34):

```json
{ "id": "amend", "type": "form", "command": "cmd.amend-order", "table": "orders",
  "params": { "orderId": { "scopes": "orderId" } },
  "linking": { "consumes": [ { "type": "org.example.order", "reaction": "parameter",
                               "fields": { "orderId": "id.orderId" } } ] },
  "config": { "load": { "orderId": "orderId", "qty": "qty", "limitPrice": "price" } } }
```

**Publish** applies the record view's one-row rules to `table` and `params` (fact 9): non-empty key,
every key column scoped once, `parameter` the only reaction. `load` maps a **command param** to a
**column**; each key is a param of the command and each value a column of the table, of the param's
type (an `enum` param may take a `string` column; a `list` param takes none). The column checks are
skipped on a virtual table, whose columns are reconcile's to know, as for view params (doc 07).
`table`, `params` and `load` are all or nothing.

**The target row's identity.** The command inputs that say which row is amended are the params `load`
maps from **key columns**. Publish requires `load` to map **every** key column of the table, each to
one param, so the whole identity is bound; and requires each such param to be **`required: true` with
no `visibleWhen` or `requiredWhen`** in the command, so it is never stripped and the server refuses a
frame without it. Each is read-only and exact (below), so a submission always names the row the form
shows. The `required` rule is what holds across an activation: a form still mounted on an older
binding (D9) that sends an identity param the new command no longer has, or hides, is refused while the
new document still has an edit form that loads the command's identity, because that identity param is
required and absent. **Residual case:** a republish that also removes every such edit form leaves
nothing that forces the new identity param to be required, so in the window before the client learns
of the update an old form's frame could reach the servicer without it. A command that amends a row is
therefore documented as one whose servicer refuses a frame with no identity, as any servicer must
refuse a request naming no target.

**A command whose meaning changes under a connected client.** A republish can keep a command id and a
required identity param (`id: int64`) while rebinding the edit form's `load` to another column
(`orderId` → `replacementOrderId`); a form on the old binding then sends a valid `id` that means another
row, and nothing in a COMMAND frame says which document it was built from (`command.proto`). The window
is not specific to edit forms (an action whose `bind` changes meaning has it too), and it is **not
dev-only**: metadata activates at boot, so every deploy that changes the document restarts the server,
and every connected client reconnects with its old model still mounted. The worker is `ready` on
WELCOME before any metadata is fetched (`worker-core.ts:970`, RESUMED :999), and the shell's
reconnect `refresh()` is a `getMetadata()` round trip plus an interpret pass (`app-shell.tsx:6018-6080`),
so for that long a click sends a frame built on the old document. The dev-only push path
(`DevMetadataController`, `@Profile("dev & !demo & !demo-system")`) has the same window between the
server's activation and the push reaching the client.

**This ADR does not close that window; it is a pre-existing, accepted risk** (product owner,
2026-11-19), tracked as [#366](https://gitlab.com/soliscode/soliscode-webui/-/issues/366) and proposed
as a release blocker (doc 16). An edit form makes it likelier to matter, but does not create it: an
action bound to `row.orderId` has the same window today. The cure for every surface and both paths is
one server rule, a metadata revision carried on COMMAND and checked by the router, as `ActionParamsGet`
already does (`metadata_version`/`metadata_etag`, `command.proto:66-70`, refused as
`ACTION_PARAMS_STALE_METADATA`, `ActionParamsRules.java:167-176`). A client-side hold in the worker was
designed and set aside (stand-in rounds 6-8): binding each lift to its arm needs per-port epochs and
the worker driving the shell's refresh, and it would still leave the push path open.
Pinned by `metadata/vectors/view-params/`.

**Loading.** States are the record view's (unset, loading, not-found, refused), then the form; params
persist in `viewState` as a record view's do. The form loads when the row first arrives for a scope:
each mapped param from the row, the rest from their defaults. A cell becomes a `CommandValue` of the
param's type and then a form value through `fromCommandValue` (fact 7), the one converter:
- a param loaded from a **key column** takes the view param's value (the exact scope string, never the
  rounded cell, fact 8) and is **read-only**, so the form cannot amend a row other than the one it
  tracks;
- a **timestamp** keeps its loaded wire value exactly. Form controls work in milliseconds, so a value
  with sub-millisecond digits (`1_000_001` µs) would otherwise display as `1000` ms and send
  `1_000_000` µs. The form holds the loaded `CommandValue` beside the control; until the user changes
  that field, submit sends the held value and comparison uses it. An edit replaces it with the
  control's value. The same hold serves every mapped param, so an untouched field always sends exactly
  what was loaded;
- an int64 or timestamp cell that is not a safe integer is **not loaded**: the field is left empty with
  *"too large to load exactly; re-enter it"*, since a rounded id or time is a wrong value that looks
  right. Exact int64 cells are a follow-up;
- a cell whose type does not convert to the param's (possible only on a virtual table) loads nothing
  for that field and logs a warning; a string outside an enum's `values` loads and shows the enum error.

**Comparison** is exact, in `CommandValue` space: bigint equality for int64 and timestamp, the decimal
comparison the field contract already uses for bounds (so `"1.50"` equals `1.5`), `===` otherwise.
"The form's value" is its `toWire` result (an invalid value never equals a row value). A mapped cell
that was not loaded (an unsafe int64 or timestamp, or a non-convertible cell) has no exact value, so it
takes no part in conflict or follow decisions. A float64 `NaN` equals a `NaN` here, so a `NaN` cell is
not a permanent conflict.

**The row changes while the form is open.** The form loads **once** per scope, and a row change never
overwrites a value, with one window of exception:
- **After the form's own success.** A successful result re-baselines: the loaded values become the row
  **as of the result**, and the form reloads to them (so a delta that landed during flight, or a value
  the servicer normalised, is shown rather than left behind). Until the user's first edit after that, a
  row change reloads the form silently too, since the delta of the amend may arrive after its result.
  This keeps a successful amend from warning about itself. A freshly loaded form never follows.
- **Otherwise**, a mapped param is in **conflict** when the row's value differs from the one loaded and
  from the form's value. The notice *"This row has changed since it was loaded"* with **Reload** is
  recomputed on each row change and each edit, so it goes away if the row reverts or the user matches
  it. This holds whether or not the user has edited anything: an untouched form whose row moved shows
  the notice too, so nobody submits values they did not see. Reload reloads the whole form as a first load does (mapped params from the row, the rest to
  defaults). While a command is in flight (sent or acked) the notice is held, since the form is
  read-only.
- **Deleted**: *"This row no longer exists"*, and submit is disabled. If it returns, it is a change.

**A re-scope** (a new link value or pick) remounts the form on the new row, discarding edits, as a
record view clears its row (ADR-0033). So does a terminal stale reject's `requestReload`. A command in
flight then is reported through the notification panel (D8). The re-baseline after a success reloads
**mapped** params only: under `keep` an unmapped param (a free-text `reason`, say) stays as the user left
it, and under **`reset`** it returns to its default. A delta that lands after the result **and** after
the user's next edit raises the notice about the form's own amend: truthful, and pinned by a test.

### D8. A form's outcome reaches the notification panel

`CommandForm` gains a `notify` prop, the same `center.raise` the form-less senders use (fact 10), and
both hosts pass it: `mountFormView` (a new dependency) and the action dialog (`app-shell.tsx:278`). A
form raises a notification for a reject and for a timeout (T9, T10), as well as showing them
inline. On unmount with a command still in flight, the form does not unsubscribe: it hands the handle
to `notify`, which reports its terminal reject or timeout, and then disposes. This is what makes a
re-scope (D7), a closed panel or a dismissed dialog lose no outcome. Built for every form, edit or not,
since T9 asks for it.

### D9. Re-adoption

A metadata update reaches a mounted form through `readopt` (fact 11):
- `layout` and `onSuccess` are presentation: `readopt` re-renders from `nextView`'s, in place;
- a change to `table`, `params` or `load`, adding or removing them included, is **breaking**: it
  changes which row the form edits, so `model-diff` classifies it so. As for every breaking change
  (`model-diff.ts:214-215`), the panel keeps running its old definition, badged, until the user
  reloads it; the reload discards edits, which is the user's choice to make, not the update's. Until
  then the stale edit form is **not submittable** (*"This form changed; reload it to submit"*), since
  its binding no longer matches the command the server validates against. In the window before the
  client learns of the update, D7's `required` rule refuses a frame **missing** the new identity
  param (a regression case asserts that rejection, with no handoff); a frame whose identity now means
  another row is not caught, and is #366;
- rule changes ride the command, which `readopt` already re-renders.
`model-diff.test.ts` gains a case for each.

### D10. What the client does with a document publish did not check

The client's read is lenient, pinned by the `client` half of `metadata/vectors/view-params/form-views.json`:
- a `layout` whose shape is malformed (not `{ sections: [ … ] }`, or no sections) is ignored and the form
  uses the default layout. Within a well-formed one the sections are kept: an unknown id is dropped, a
  repeated id keeps its first placement, an out-of-range `columns` reads as 1, and a param left out is
  appended in an untitled trailing section, so nothing is unreachable (amended in review: discarding the
  whole layout for one bad id would undo every other section the author drew);
- an unknown `onSuccess` is `keep`, and so is `close` on a form that is not its panel's only view;
- a partial `table`/`params`/`load` set, or a malformed one, renders the view's problem state
  (*"This form's row binding is invalid"*), never an empty amend form;
- a rule that does not parse is false (hidden, not required, read-only) and logs a warning. The server
  would have refused its compile.

## Consequences

- A rule is now authoritative: a form-less sender (fact 1: a `mode: "submit"` action, a toggle, a
  dropdown, a per-row bulk, a pack command, a grid edit) that omits a param its rule requires is
  rejected with a field error, and a value it sends for a hidden param is dropped. No bundled document
  declares a rule (they cannot below 1.34).
- The expr vectors are now a cross-language contract; a grammar change must keep both evaluators in
  step. CLAUDE.md's example of a one-side-narrower fixture (expr value expectations) goes stale.
- `CommandRequest.params`' javadoc (webui-datasource-spi, a published surface: the plugin template gate
  runs) is scoped to "the declared parameters, validated by the host".
- Out of scope, as follow-ups: [#366](https://gitlab.com/soliscode/soliscode-webui/-/issues/366) (a
  metadata revision on COMMAND, D7); [#367](https://gitlab.com/soliscode/soliscode-webui/-/issues/367)
  (undeclared ids pass through, D2); [#368](https://gitlab.com/soliscode/soliscode-webui/-/issues/368)
  (a static check of enum literals in rules); [#370](https://gitlab.com/soliscode/soliscode-webui/-/issues/370)
  (per-field column spans); [#369](https://gitlab.com/soliscode/soliscode-webui/-/issues/369) (exact int64 row
  cells); `persistDraft` (T14).

## Implementation notes

What the build settled that the decisions above leave open, each pinned where stated:
- **Exhaustion attribution.** Evaluation stops at the first oversized read, so the error lands on that one
  param (`ExprBudgetException.readAs` / `ExprBudgetError.readAs`); a concatenation crossing the cap from
  values within it blames every present param the rule reads (`rules.json`).
- **`enabledWhen` never rejects.** The server does not compile it, so on the client an exhausted or broken
  `enabledWhen` reads as disabled, not as a rejection, keeping the two sides' acceptance equal.
- **The row-editing form** is the record view's subscription with a `RecordPresenter` seam
  (`record-view.ts`), rendering `RowEditSession` (`row-edit-form.tsx`). A badged panel reaches its views
  through `MountedView.stale` (D9).
- **A timestamp control** takes a millisecond prefill: the picker needs a dayjs, so `dayjs` became a peer of
  `@soliscode/components` (the pre-existing server-defaults prefill had the same gap).
- **`model-diff`'s form branch** used to return before a form's `params` and linking were compared; it now
  falls through, so a re-scoped row-editing form is breaking too.

## Alternatives considered

- **Rules on the view (forms.md T6 as written).** Rejected by the product owner: advisory only, and
  the dialog and form-less senders skip it.
- **Keep a hidden param's value on the server.** Rejected (round 1 Blocker): skipping its validator
  would hand the servicer an unvalidated value under a declared id, and the form and the form-less
  senders would deliver two shapes.
- **Live-follow untouched fields while editing a row.** Rejected by the product owner in favour of the
  notice: a value that changes under the user's eye is worse than a stated conflict. D7 follows the row
  only in the window after the form's own successful result, which shows the user the outcome of what
  they just sent.
- **Follow the row while the form is pristine** (round 1's revision). Rejected (round 2): it is
  live-follow for a form the user is reading but has not edited, and they may submit what they read.
- **Server evaluation through the CEL library the virtual tables use** (`CelExpression`). Rejected: a
  different grammar from the client's subset, so the two sides would disagree on what an expression
  means.
