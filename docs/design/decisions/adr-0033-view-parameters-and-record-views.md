# ADR-0033 — View parameters, a `record` view type, and data-backed selectors

**Status**: Accepted
**Extends**: [ADR-0015](adr-0015-versioning-and-compatibility.md) (metadataVersion 1.11 and 1.12),
[ADR-0016](adr-0016-panel-linking-fdc3-channels.md) (a fourth consume reaction),
[ADR-0029](adr-0029-action-controls-pinning-and-servicing.md) (a view-toolbar control that is not an
action)
**Date**: 2026-09-09
**Amended by**: [ADR-0055](adr-0055-form-rules-layout-row-editing.md) D7 (1.34): view `params` are also
valid on a `form` view that edits one row, under the same one-row rules
**Issue**: #180

## Context

A panel that shows **one** record — chosen from a dropdown, and re-pointed by a link from a list
panel — is not expressible in metadata today. Three separate-looking gaps turn out to be one.

**A dropdown cannot select a row.** `control: "dropdown"` (ADR-0029 §3) targets a **command** and
supplies exactly one enum-typed param. There is no target meaning "scope this view to the picked
value", so the control cannot exist except as a command invocation.

**Its choices cannot come from live data.** They are either the command's declared enum `values[]`
— static, authored — or `optionsFromServer`, a server servicer answering over `ACTION_PARAMS_GET`
(SWP 1.17). Neither is "the `pid` column of the processes table", which is the list a user wants and
which changes every second.

**The link and the control would be two states for one fact.** A consume reaction lands as a link
overlay pushed at the grid or the subscription (`PanelLinkOverlay.applyFilter`, realized as a
membership-scoping `SUBSCRIBE_UPDATE`); an action dropdown's value is separate state inside the
action's own control. Wiring one to the other is possible and is the wrong shape: this repo has
twice shipped a feature whose two halves looked wired and were not (#145's `setOverride` with no
callers, #143's optional parameter nobody passed). A control that displays one value while the
subscription is scoped by another is that failure with a user-visible symptom.

The three collapse into a single missing concept: **named view state that scopes the subscription,
which both a control and a reaction write, and which the control reads back.** Given that, "the link
moves the dropdown" is not a feature to wire — it is what one piece of state does.

A fourth gap is genuinely separate. `table | chart | form | editor | custom` has no view type for a
single record: a one-row table renders its columns horizontally and gets worse as the field count
grows, which is the wrong shape for a detail panel.

## Decision

### 1. A view declares `params`: named state that scopes its subscription

```jsonc
"view": {
  "type": "record",
  "table": "processes",
  "params": { "pid": { "scopes": "pid" } }
}
```

**`params` are publish-valid on a `record` view and nowhere else**, in 1.11 and 1.12. The concept is
general and the widening is additive, but a param on a `table` view would have to compose with that
view's user filter, its search box and its `filter`/`resubscribe` overlays — four scopings of one
subscription, whose composition §5 can state but nothing yet exercises. Restricting it now makes
every one of those questions moot rather than answered-in-theory, and the rule that admits them later
is written below rather than discovered later.

A param has a name (unique within the view) and `scopes`, naming a **column on the view's own bound
table**. Its value scopes the view's subscription to `<column> = <value>`, through the existing
`SUBSCRIBE_UPDATE` path that the `resubscribe` reaction already uses — no new data-plane mechanism,
and no new protocol version.

> **Corrected in implementation (and again by ADR-0035).** The record view does **not** re-scope
> through `SUBSCRIBE_UPDATE`: a filter update produces no fresh `SUBSCRIBED` echo, and that echo is
> the only signal separating *loading* from *not-found*, so it re-scopes by a fresh `SUBSCRIBE` with
> a `repoint()` on the store. ADR-0035 then changes the second half too — where a param names a
> column that is a **source param** of its table, the value travels as a `Subscribe.params` entry
> rather than as a filter clause, because a param that says which data *exists* cannot be advisory.
> The server still derives an equality predicate over that column for the subscription's view, so the
> scoping described above still happens; it is simply no longer the client's filter that does it.

**One state, two writers, last write wins.** A control and a reaction write the same slot; the
control renders the slot's value. A user picking from the dropdown while the panel is linked
overrides until the next context arrives. There is no detach mode and no precedence rule — a
precedence rule would mean the control could display a value the subscription is not using, which is
the two-state failure this ADR exists to avoid.

> **Amended (#323): a draft while the view is UNSET.** When some param has no value, a pick cannot be
> a whole answer (below), and with two controlled params and no link the view could never leave
> UNSET. So while the slot is empty, a control shows its own **draft** pick, and the strip writes one
> whole answer once the drafts and the values cover every param. This does not reopen the two-state
> failure: an UNSET view has no subscription, so no value is in use that the draft could contradict.
> While the view is UNSET a draft **beats** a value its param already has: such a value can only come
> from a partial restore, and the pick is newer (the value winning would snap the dropdown back and
> write the restored value in place of the pick). Once the view holds a whole answer, from a link or
> from the strip, every draft is discarded and the view is the one state again. Drafts are not
> persisted (a reload drops a half-made choice). The rule applies to the record view and, from #323,
> to the scoped table view.

**Writes are atomic across a param SET.** A composite key needs every part changed together: applying
`pid` and then `startTime` from one context as two writes opens a subscription scoped to a
half-updated key, which matches nothing or — worse — matches the wrong record for one frame. One
write batch, one `SUBSCRIBE_UPDATE`.

**Persisted in `viewState`.** A first draft did not persist, on the argument that the bus retains
context per channel-and-type in the SharedWorker, which outlives a page reload, so a linked panel
repopulates for free. That argument is too weak to build on: it does not survive the last window
closing (the worker dies with it), it says nothing about a workspace restored into a fresh session,
and it cannot restore a **dropdown-originated** value at all, because a manual pick is not a
broadcast and is retained by nobody. Persisting the value is simpler than reasoning about when replay
happens to cover for it — and it costs nothing, because the not-found state below is already required
for a process that exits while you are looking at it.

**On restore, the persisted value hydrates first and a replayed context overwrites it.** Both can
exist — a workspace restores a panel that both persisted a pid and re-joins a channel holding a
retained context — so the order is fixed rather than racing: hydrate from `viewState` (so an unlinked
panel is immediately what it was), then let `join`'s replay write over it. The source's current
answer outranks this panel's last one, which is what reopening a linked workspace should show, and it
is the same last-write-wins rule with its order named.

**The param is source-agnostic, and outlives the link.** Cutting a link does **not** clear it: the
record you were looking at stays on screen, for the same reason ADR-0032's event log does not erase
itself when you stop following a panel. Moving a panel to another window carries the param with its
`viewState`, like any other view state, so the panel arrives showing what it showed.

**Unset is a state, not a default.** There is deliberately no `default`: an arbitrary starting row is
a wrong answer that looks like a right one, and for a pid it is meaningless.

### 2. A param may declare a control, whose choices come from a table column

```jsonc
"params": {
  "pid": {
    "scopes": "pid",
    "control": {
      "kind": "dropdown",
      "label": "Process",
      "from": {
        "table": "processes",
        "value": "pid",
        "label": "name",
        "orderBy": { "column": "cpuPercent", "direction": "desc" },
        "limit": 200
      }
    }
  }
}
```

`from.table` may differ from the view's bound table — that is the normal case for a detail panel fed
from a list table. The control renders in the **view toolbar strip**, before the actions, so a
one-view panel folds it into the panel header exactly as #158 folds the toolbar. No new chrome.

`orderBy` is **structured**, not a `"column direction"` string: a string needs a grammar, a parser
and a cross-language pinning of that parser, for an ordering pair the schema can simply spell.
`orderBy` and `limit` are both **required**, not optional with defaults. `limit` is an integer in
**1..1000** — a stated range, because "out of range is a publish rejection" is not a testable rule
without one, and the cap is what keeps a UI control from opening an unbounded subscription. The option list is a real
subscription: the data layer has no column projection, so its rows arrive whole, and an unbounded
list over a 10 000-row table is a data-plane cost hidden inside a UI control. Requiring both makes
the cost authored rather than defaulted.

**The current value is always an option, whether or not the list contains it.** This is the case that
breaks the one-state claim if it is left implicit: a list capped at the top 200 by CPU, and a link
delivering a pid that is not in that 200 — the record renders the process while the control renders
nothing, which is the two-state symptom in the one place the ADR promised it could not occur. So the
control **injects** the current value as an entry when the fetched list lacks it, labelled **by the
value itself** and marked as injected, so "not in the current top 200" stays visible rather than
being disguised.

Labelled by the value and not by anything cleverer, deliberately. `from.label` is a column on the
**option** table, which need not be the view's bound table and need not share a column with it, so
labelling an injected entry from the record's own row is either a cross-table guess or a validation
rule constraining two unrelated schemas. The value is always present, always correct, and the record
it names is already on screen directly below the control.

Duplicate values in the fetched list are de-duplicated **first wins in `orderBy` order**, so the list
is a function of the data rather than of arrival timing.

A param with no `control` is **link-driven only**, which is a legitimate panel: the detail view that
follows a list and offers no local choice.

### 3. A fourth consume reaction: `parameter`

```jsonc
"linking": {
  "consumes": [
    { "type": "org.soliscode.process", "reaction": "parameter",
      "fields": { "pid": "id.pid" } }
  ]
}
```

Reactions become `filter | resubscribe | highlight | parameter`. The `fields` map keeps its direction
— target ← source — but its left-hand side names a **declared param**, not a table column. That
namespace switch is explicit in the reaction name, so a param and a column may share a name without
ambiguity; publish-time validation checks the left side against the view's `params`.

**An unmappable context leaves every param unchanged.** If a mapped path is absent, null, or of an
incompatible type, the reaction is a no-op and is counted, exactly as ADR-0016 already specifies for
consume mappings ("an unmappable context is ignored and counted, never thrown into the panel").
Partially applying it would compose a key out of two different contexts — the atomicity rule in §1
seen from the other side.

### 4. A `record` view type, and the rules that make it total

`record` binds a table and renders **one** row as label/value pairs. It accepts the **same column
configuration shape** a `table` view does, in its own `config`, so labels, order, visibility and
formatting are one implementation rather than two; with no column config it derives from the table
schema in declared order. It does **not** reference another view's config — a table view for the same
table may not exist, and there may be several.

**Its params must cover the bound table's key exactly.** Publish-time, checkable, and what makes "one
row" true by construction rather than by hope:

- the bound table declares a **non-empty** key (otherwise the rule is vacuously satisfied);
- **every** key column is scoped by a param, and **no two** params scope the same column (two scopes
  on one column compose to an unsatisfiable filter);
- each param's value type is compatible with the column it scopes, and with `from.value`'s column
  when it has a control.

A scope on a non-key column can legitimately match many rows, and a record view that silently
rendered the first of them would be a wrong answer that looks like a right one. An app that wants a
non-key scope wants a `table` view.

**Only `parameter` may be consumed by a `record` view.** `filter` and `resubscribe` are second
mechanisms for scoping the same subscription, and `highlight` presupposes a selection a record view
does not have. Publish rejects all three on a `record` view — and, per §5, rejects `params` alongside
a `filter` or `resubscribe` reaction on **any** view at **any** version, so the pair cannot arrive
through a later widening either.

**Four states, not two.** Streaming makes "no rows" ambiguous, so the view distinguishes:

| state | when | what it says |
|---|---|---|
| unset | no param value | "Select a process" |
| loading | subscription open, snapshot not yet complete | a skeleton, not an answer |
| found | snapshot complete, one row | the record |
| not-found | snapshot complete, zero rows | "Process 4821 is no longer running" |

**A param change clears the displayed row until the new snapshot completes.** Holding the previous row
under the new value shows the old process labelled as the new one — a wrong answer that looks right,
and the failure this table exists to prevent.

### 5. Query composition

Today the question does not arise: `params` are valid only on a `record` view (§1), which has no user
filter, no search box, and may consume only `parameter` (§4). The composition surface is empty by
construction, which is why the restriction is worth more than a specification.

The rule for **widening** params to other view types, written now so that widening is a change to one
paragraph rather than a rediscovery:

- A param scope is the view's **base scope**, carried on the subscription.
- A user filter and the search box **AND onto it**; neither may widen past it.
- A `filter` or `resubscribe` reaction may not coexist with `params` on any view, at any version.
  Both scope the same subscription, their composition is undefined, and defining one would make the
  simple case pay for a combination nobody has asked for. Publish rejects the pair.

### 6. What a record view does NOT do

It **emits nothing** — not a declared context, and not the framework panel event (ADR-0032), whose
rule stays "table views only". A parameter change is a plausible thing to emit, which would make a
detail panel a source as well as a sink; it is deliberately not in this ADR, because the emit would
need its own trigger vocabulary (`parameter` alongside `selection`) and nothing yet asks for it.
Stated so the absence reads as a decision rather than an oversight.

## Consequences

**Positive.** One concept closes three gaps, and the behaviour the user asked for — the link moving
the dropdown — is not wired but implied. The scoping rides machinery that already exists
(`SUBSCRIBE_UPDATE`), so there is no protocol change. A `record` view is reusable well beyond this
panel.

**Negative.** A param control's option list is a **second subscription** per panel, bounded but real.
The view toolbar now renders something that is not an action, which ADR-0029 did not anticipate. And
the injected current-value entry means the control's option list is not purely a function of the
fetched rows, which is a small special case in a place that would otherwise be uniform.

**Not addressed.** A richer server-side process table: `ProcessSample` carries eight fields, and OSHI
offers many more (path, command line, parent pid, priority, virtual size, open files). The framework
work does not depend on it and it is sliced separately. Also not addressed: params on `chart` or
`gauge` views — the concept is general, the implementation lands for `record` first, and widening it
is additive.

## Follow-up obligations

*Docs to update*, in the slice that changes the behaviour they describe:

- [system/07-metadata-schema.md](../system/07-metadata-schema.md) — the view-type list, `params`,
  the fourth reaction, and the `metadataVersion` history. **Its `list` param paragraph annotates
  "(1.11, ADR-0019 §bulk)" while nothing gates `list` on a schema version and 1.11 has never
  existed** — a stale annotation that reads as a conflicting claim on the version this ADR takes;
  correct it in the same pass.
- [components/frontend/app-shell.md](../components/frontend/app-shell.md) — the view component map.
- [components/frontend/panel-linking.md](../components/frontend/panel-linking.md) and
  [features/panel-linking.md](../features/panel-linking.md) — the reaction list, which both state as
  three.
- [components/frontend/actions-framework.md](../components/frontend/actions-framework.md) — the view
  toolbar renders a non-action control.

*Versioning.* Two bumps, one per slice, each landing a **complete** schema surface:
**1.11** the `record` view type, `params` with `params.<name>.scopes`, and the `parameter` reaction;
**1.12** `params.<name>.control`. (`params` is an object keyed by param name throughout — the name is
identity, and a list would need a `name` field and a uniqueness rule to say the same thing.) One bump across both slices would leave `main` advertising a version it only
partly implements between two merges — a document valid against published 1.11 that the deployed
client silently under-renders. Per doc 07 §Versioning the client tolerates an unknown **minor** within
a known major, interpreting with the rules it knows, so a 1.12 document reaching a 1.11 client keeps
its record view and drops the control; the server rejects an unknown version at publish. No SWP
change.

## Implementation slices

Ordered so nothing half-ships, and so no slice ships an API with no caller — ADR-0031 slice 2's
lesson, which cost a round of review to learn.

1. **metadataVersion 1.11**: the `record` view type, `params`, the `parameter` reaction, and the
   demo-system panel wired link-only. Framework and its first caller together, demoable end to end:
   link Process Detail to Processes, click a row, the detail shows that process. No dropdown yet.
2. **metadataVersion 1.12**: `params.<name>.control` — the dropdown, its table-backed option list, the
   injected current value, and the read-back that makes an incoming link move it. Added to the same
   panel.
3. **The richer `process-detail` table** (server-side OSHI fields), if wanted — metadata + plugin
   work, no framework change.

## Testing

Each fails when the property is removed, rather than restating it:

1. A context arriving on a linked channel moves the **control's displayed value**, not just the data —
   the one-state claim, and the assertion that fails if the two are ever wired separately.
2. Picking in the dropdown while linked overrides the link; the **next** arriving context overrides
   the pick. Both directions, so "last writer wins" cannot pass as "one writer always wins".
3. A linked value **outside** the option list's `limit` still renders as the control's value, marked
   as injected and labelled by the value — the case where a bounded list and a one-state control
   disagree. Asserted with `from.table` **different** from the view's bound table, which is the shape
   that tempts a cross-table label lookup.
4. The four states are four: unset, loading, found and not-found are asserted against four distinct
   renderings, since one message for several passes trivially. A param change asserts that the
   **previous row is gone** before the next snapshot completes.
5. A `record` view whose params do not cover the bound table's key exactly — missing a key column,
   two params on one column, or a keyless table — is **rejected at publish**, all three cases, and the
   client drops it.
6. A `record` view declaring a `filter`, `resubscribe` or `highlight` consume rule is rejected; so is
   `params` on a non-`record` view; so is `params` alongside a `filter` or `resubscribe` reaction on
   any view. Three rules, three cases — one of them passing is not the other two passing.
7. A context whose mapped path is absent or wrongly typed leaves **every** param unchanged and is
   counted — asserted on a two-param view, where partial application is what atomicity forbids.
8. The option list respects `limit`, states that it truncated, and de-duplicates first-wins; a
   `from.table` the app does not declare, an `orderBy` naming a missing column, and a `limit` out of
   range are publish rejections.
9. A param value **persists across a reload** and re-scopes the subscription on restore; a value whose
   row no longer exists renders not-found rather than empty or stale. On a restore where the panel
   both persisted a value and re-joins a channel holding a **different** retained context, the
   **replayed** one is what ends up on screen — the ordering rule, which a test that restores only an
   unlinked panel cannot see.
10. A 1.12 document reaching a client that knows only 1.11 keeps its `record` view and drops the
    control, rather than dropping the view or crashing.
11. Cutting the link leaves the record on screen, and moving the panel to another window carries the
    param with it — both cheap to reach and both stated as decisions in §1, which is exactly the kind
    of claim that survives its own deletion when nobody asserts it.
