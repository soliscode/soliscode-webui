# ADR-0055 — Forms: rules on command params the server enforces, sections, `onSuccess`, editing a row

**Status**: Proposed (#281), 2026-11-19.
**Issue**: [#281](https://gitlab.com/soliscode/soliscode-webui/-/issues/281) (doc 16 §Forms)
**Feature spec**: [features/forms.md](../features/forms.md) (T6, T8, T12, T16)

**Amends**
- [features/forms.md](../features/forms.md) T6: cross-field rules move from the form **view's** config
  to the command's **params**, and the server enforces the one that decides a value is required.
- [ADR-0019](adr-0019-actions-framework.md) B5b-2: the action-expression subset gains a **Java
  evaluator**, so the server no longer only parse-checks it; `metadata/vectors/expr/` becomes two-sided.
- [ADR-0033](adr-0033-view-parameters-and-record-views.md): view `params` become valid on a `form` view,
  under the record view's one-row rules.

## Context

doc 16 §Forms lists four things the first public release needs from forms: sections and columns (T12),
cross-field rules (T6), editing an existing row, and `onSuccess` read from metadata (T8). The product
owner settled two choices on 2026-11-19: rules live on the **command**, enforced by the server, and a
form editing a row **loads once and shows a notice** when the row changes underneath it.

### Facts

Each is the command or file that shows it.

1. **CommandForm has three call sites**: the `form` view (`form-view.tsx:38`, `:51`) and the action
   parameter dialog (`app-shell.tsx:278`, `onSuccess="close"`). Four other call sites submit without a
   form (`grep -rn "tracker.submit" client/packages/app-shell/src`, non-test): `submit-invoke.ts:91`
   (`mode: "submit"` actions, toggles, dropdowns via `choice-invoke.ts`, pack view `commands` via
   `pack-commands.ts`), `bulk-invoke.ts:218` (`bulk: "per-row"`), and `table-view.ts:552` (a grid
   inline edit, tables.md T14).
2. **`onSuccess` is a CommandForm prop** (`command-form.tsx`, default `keep`), never read from metadata:
   `mountFormView` passes neither it nor `onClose`.
3. **The server validates each param alone** (`ParamValidator.validate`, called per declared param by
   `CommandRouter.validate`, `CommandRouter.java:392`), against the typed carriers `Long` (int64,
   timestamp), `Double`, `BigDecimal`, `String` (string, enum), `Boolean` and `List`. A rejection is a
   `COMMAND_REJECT` with `field_errors[]`, which the form already maps onto fields (T9).
4. **The server has an action-expression parser and no evaluator.** `ExprParser` (webui-expr) checks,
   trims and reports roots and members (`rootsOf`, `membersOf`); it builds no tree. Its source and
   depth bounds (2000 characters, depth 256) match the TS parser's. `webui-command` depends on
   `webui-metadata`, which depends on `webui-expr` (the poms).
5. **The TS evaluator's value domain** (`@soliscode/expr` `evaluate.ts`) is JS numbers, strings,
   booleans, null, lists and records. A missing own key reads as `undefined`, which is not `== null`.
   A record indexed by a number converts the index with `String(n)`. Equality is `===`, so `0 == -0`.
6. **`ExprParser.membersOf(src, root)` is empty-or-null** exactly when some use of `root` is not
   `root.<ident>` (`metadata/vectors/expr-roots/roots.json`). ADR-0048's pack `commands` uses it to
   admit only `intent.<declared param>`.
7. **The client's wire values** (`CommandValue`, `connection/status.ts`) are `bigint` for int64 and
   timestamp (epoch **microseconds**), a string for decimal, a number for float64.
8. **A record view's one-row rules** (doc 07 §View parameters): the bound table has a non-empty key,
   every key column is scoped by exactly one param, a record view consumes only with `parameter`.
   `mountRecordView` (`record-view.ts`) already implements unset, loading, found, not-found and refused,
   the generation guard against a stale scope's rows, and the param controls.
9. **The current metadata minor is 1.33** (`MetadataValidator.java:91`).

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
- **`visibleWhen`** false: the field is not shown, is not validated, is **not sent**, and is not
  required. `required: true` therefore means *required while visible*.
- **`requiredWhen`** true: the param is required, exactly as `required: true` is. A param may not
  declare both `required: true` and `requiredWhen`.
- **`enabledWhen`** false: the field is read-only. Its value is still validated and sent (a value the
  user cannot change is still the command's value). Presentation only; the server never reads it.
- Every surface applies them: the form view and the action parameter dialog alike, since both render
  the command (fact 1).

**Why on the command, not the view.** "A limit order needs a price" is a property of the command. On the
view it would be advisory (the server could not see it), and the action dialog and every form-less
sender would skip it.

### D2. One evaluation, defined over the values that are sent

A param's **effective value** is its wire value (the one sent, or received) as an expression value:
int64 and timestamp as a number (timestamp in epoch microseconds), decimal as the number nearest its
digits, float64, string, enum and bool as themselves, a list element by element. An absent param is an
**absent key**, so presence is `has(params.x)`; `params.x == null` is false for an absent param, as in
every other expression (fact 5). Numbers are doubles on both sides: `Number(text)` and
`BigDecimal.doubleValue()` / `(double) long` both round to nearest, so they agree; past 2^53 a rule
compares a rounded value, and the server's bound checks stay exact.

Visibility is evaluated first, in **dependency order**: a param's `visibleWhen` sees only params
already decided, and a **hidden param reads as absent** to every later rule. Publish refuses a cycle
among `visibleWhen` dependencies (a self-reference included), so the order exists. `requiredWhen` and
`enabledWhen` are then evaluated over the visible values. A rule that fails at runtime (a type error)
is **false**, as an action guard is: a broken `visibleWhen` hides, a broken `requiredWhen` does not
require.

The client evaluates this over the values the form **would send** on every change (an invalid value is
absent). The server evaluates it over the params it **received**, before the per-param validators, and
then applies `ParamValidator` with `required` replaced by the effective requiredness and a hidden param
skipped. A value received for a hidden param is **neither refused nor stripped**: it reaches the
servicer as before. Refusing it would break form-less senders (fact 1) that bind every param, and
stripping it would change what a servicer receives today. A hidden param's value is only ever the
sender's choice.

### D3. A Java evaluator twin, pinned by the existing vectors

`webui-expr` gains `Expr` (a parse to an immutable tree, `ExprParser`'s grammar) and `Expr.bool(ctx)`,
porting `evaluate.ts` arm for arm: own-key reads, `has`, `size`, short-circuit `&&`/`||`, `==` as
primitive double equality (so `0 == -0`, `NaN != NaN`), Java `%` and IEEE arithmetic (which equal JS's),
string `<` by UTF-16 code unit (`compareTo`), `size` in UTF-16 units. `undefined` is a distinct sentinel
from `null`.

`metadata/vectors/expr/expressions.json`'s `value` and `bool` cases are run by a new Java test as well
as by the TS one. The one narrower contract (CLAUDE.md): a record indexed by a non-string throws on the
Java side, since `String(n)` would need JS number formatting; D1's members rule makes that unreachable
from a command rule (`params` is the only record and is only read as `params.<id>`), and the vectors
mark those cases client-only. Evaluation is bounded by the parser's depth (256) and is linear in a
list param's length (`in`, `size`).

### D4. Publish rules for D1

From 1.34, `CommandRules` (the one copy publish and `CommandCatalog.compile` share) refuses:
- a rule key below 1.34 (*"requires metadataVersion 1.34"*), or a value that is not a string;
- a rule that does not parse, reads any root but `params`, reads `params` other than as
  `params.<id>`, or names an id that is not a param of the command;
- `required: true` together with `requiredWhen`;
- a cycle among `visibleWhen` dependencies.

A blank rule is absent, as a blank action guard is. No static type check: the grammar has none, and a
rule comparing an enum to a value outside its `values` is a follow-up issue, not this ADR.

### D5. Sections and columns

A form view's `config.layout` (1.34):

```json
"layout": { "sections": [
  { "title": "Instrument", "columns": 2, "fields": ["symbol", "side"] },
  { "title": "Pricing",    "columns": 2, "fields": ["orderType", "limitPrice", "stopPrice", "tif"] }
] }
```

`sections` is a non-empty array; each has an optional `title`, `columns` 1..4 (default 1), and a
non-empty `fields`. Publish refuses an unknown key, an id that is not a param of the form's command, an
id placed twice, and a param **left out**: hiding a field is `visibleWhen`'s job, and an unplaced
required param would make the form unsubmittable. Fields flow left to right in the section's grid; a
`list` param spans the row. Without `layout`, the form is one column in declaration order, as today.

A layout is read against the command it names. A metadata update that adds a param to the command
without placing it would fail publish, which is what makes the rule hold for a running form too.

### D6. `onSuccess` from the view

A form view's `config.onSuccess` is `keep` (default), `reset` or `close` (1.34). `close` closes the
panel. The action dialog keeps its fixed `close`. Publish refuses any other value.

### D7. A form that edits a row

A form view may declare a `table`, view `params` and `config.load` (1.34):

```json
{ "id": "amend", "type": "form", "command": "cmd.amend-order", "table": "orders",
  "params": { "orderId": { "scopes": "orderId" } },
  "linking": { "consumes": [ { "type": "org.example.order", "reaction": "parameter",
                               "fields": { "orderId": "id.orderId" } } ] },
  "config": { "load": { "orderId": "orderId", "qty": "qty", "limitPrice": "price" } } }
```

- **Publish** applies the record view's one-row rules to `table` and `params` (fact 8): non-empty key,
  every key column scoped once, `parameter` the only reaction. `load` maps a **command param** to a
  **column** of the table; each key is a param of the command, each value a column, the column's type
  equals the param's (an `enum` param takes a `string` column; a `list` param takes none). `table`,
  `params` and `load` are all or nothing.
- **States** are the record view's (unset, loading, not-found, refused), then the form. The form
  loads when the row first arrives for a scope: mapped params from the row, the rest from their
  defaults. A param control renders in the view toolbar, as on a record view.
- **The row changes while the form is open.** Values are never overwritten. A mapped param is in
  **conflict** when the row's value differs from the one loaded **and** from the form's current value;
  any conflict shows *"This row has changed since it was loaded"* with **Reload**, which reloads every
  field from the current row. A row change the form already matches (the user's own edit landing, or
  the same value typed) moves the loaded value silently, so a successful amend does not warn about
  itself.
- **The row is deleted**: *"This row no longer exists"*, and submit is disabled. If it returns, it is a
  change (above).
- **A re-scope** (a new link value or pick) remounts the form on the new row, discarding edits, as a
  record view clears its row (ADR-0033). A command already in flight completes and is reported through
  the notification panel (T9), not the remounted form.
- **`onSuccess: reset`** on an edit form reloads from the current row.

The comparison is on the wire value of each mapped param (D2's conversion), so a form showing
`"1.50"` and a row holding `1.5` as a decimal agree.

## Consequences

- A rule is now authoritative: a form-less sender (fact 1: a `mode: "submit"` action, a toggle, a
  dropdown, a per-row bulk, a pack command, a grid edit) that omits a param its rule
  requires is rejected with a field error, where it was accepted before. No bundled document declares a
  rule (they cannot below 1.34).
- The expr vectors are now a cross-language contract; a grammar change must keep both evaluators in
  step.
- Out of scope, filed as follow-ups: a static check of enum literals in rules; per-field column spans;
  `persistDraft` (T14).

## Alternatives considered

- **Rules on the view (forms.md T6 as written).** Rejected by the product owner: advisory only, and
  the dialog and form-less senders skip it.
- **Refuse a value for a hidden param on the server.** Rejected: breaks every form-less sender that
  binds all params (D2).
- **Live-follow untouched fields while editing a row.** Rejected by the product owner in favour of the
  notice: a field that changes under the user's eye is worse than a stated conflict.
- **Server evaluation through the CEL library the virtual tables use** (`CelExpression`). Rejected: a
  different grammar from the client's subset, so the two sides would disagree on what an expression
  means.
