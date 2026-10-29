# ADR-0032 — Panel events: a non-retained delivery class on the link bus

**Status**: Accepted
**Amended by** [ADR-0049](adr-0049-first-run-and-event-log-from-metadata.md) (#282): §5's
`builtinEventLog` prop is removed. The application enables the log in its metadata (`chrome.eventLog`, with
`requiredRoles`), which answers the gate's three concerns: the author asks for it, it is role-gated, and it
is validated at publish.
**Amends**: [ADR-0016](adr-0016-panel-linking-fdc3-channels.md) (retention/de-dupe are no longer
universal), [ADR-0031](adr-0031-direct-panel-links.md) (its "Unchanged" list), and
[ADR-0028](adr-0028-panel-settings-menu.md) (framework panels may go through `mountPanel`)
**Date**: 2026-09-09
**Issue**: #176

## Context

A developer wiring panel linking has no way to see what a panel emits. When a link does nothing, the
possibilities are indistinguishable from outside: the source emitted nothing, it emitted a type the
sink does not consume, the reaction did not match, or the edge was never drawn. The only instrument
is a metric counter.

Two things are wanted, and neither is useful alone: **panel events** (a table reporting that a user
acted on a row, without an app author declaring a `linking.emits` block) and an **event log panel**
that follows other panels and shows what arrives. The log is a testing surface and may live in the
client without server metadata. The events are not: they change what every table puts on the bus.

### Selections are already FDC3 context — but events are not

There is no `fdc3.selection` type, and there should not be. In FDC3 the idiom for a selection is to
broadcast **the thing selected**: a watchlist broadcasts `fdc3.instrument`, and the act of
broadcasting carries "the user picked this". That is what a declared `emits` block does today, and
it stays the only place an app asserts *meaning*.

What is missing is not a context type. It is the distinction between **state** and **events**:

| | channel context (today) | panel event (this ADR) |
|---|---|---|
| what it is | the CURRENT value of a type | something that happened |
| repeats | meaningless — de-duped | **meaningful** — the point |
| order | irrelevant; only latest matters | **meaningful** |
| a late joiner | should see the current value (replay) | must **not** see a stale one |
| lifetime | retained until superseded | none |

ADR-0016 chose retention, per-type replay and de-dupe deliberately, and they are correct **for
state**. The mistake this ADR avoids is putting an event into that slot: every property that makes
channel context right for "the current instrument" makes it wrong for "a click happened".

## Decision

### 1. A non-retained delivery class on the same bus

`LinkBusCore` gains `event(windowId, panelId, channel, context)`, a strict subset of `broadcast`:

- it resolves the channel with `channels.get`, **never `ensure`** — broadcasting to nobody creates
  nothing;
- it fans out to `state.members` with the existing per-port de-duplication and origin exclusion;
- it does **not** touch `contextByType` — nothing to retain, replay or supersede;
- it is **not** de-duped;
- it is therefore never replayed on join, by construction rather than by filtering on `cause`.

The same bus, because the fan-out, origin exclusion, member set and cross-window transport are all
correct; only the state semantics are wrong. A second bus would duplicate four things to change one.

**Wire.** `linkEvent` joins the client-only `WorkerRequest` union beside `linkJoin`/`linkBroadcast`
(`status.ts`), dispatched by the worker's plain switch. **No SWP frame, no protocol version bump**,
because none of this reaches the server. The worker→window push needs no new message: the window
discriminates on the reserved `type` (§3). One consequence to state rather than discover: the
worker's dispatch ends in `default: break;`, so a window running new code against an **older leader
or SharedWorker** has its events silently dropped — the stale-bundle hazard #121 tracks. The log
must therefore not be the only signal that linking works.

**Parity is structural, not a second implementation.** The SharedWorker and the leader-elected host
share one `LinkBusCore` instance, so `event()` cannot diverge between them; `link-bus-parity.test.ts`
gains a case to keep that visible, not to prove it.

`CHANNEL_NONE` is refused by `event()` exactly as `broadcast` refuses it.

**Rejected: a monotonic field in the payload.** A sequence or timestamp would make every event
distinct by canonical JSON and so defeat de-dupe **as a side effect**, while leaving retention,
replay and the leak below untouched — and it would die silently if a later change coarsened the
clock or tidied the field away, in the one feature that exists to observe repeats. The delivery
class is the mechanism; `at` is display data and must be provably not load-bearing (Testing 3).

**This closes a leak rather than opening one.** `broadcast` calls `ensure(channel)`, and the
idle-drop requires `members.size === 0 && contextByType.size === 0` — unreachable once anything has
been retained. ADR-0031 planned a `destroy` signal and it was never implemented. Today only panels
declaring `emits` retain, so the leak is bounded by app metadata. A **retained** framework event
would have made every table panel a user ever clicks leave a permanent `ChannelState`, keyed by an
instance id re-minted on every reopen, in a SharedWorker that outlives every window.

### 2. The event carries coordinates, not entities

```jsonc
{
  "type": "chrome.panel.selection",
  "origin": { "panelId": "panel.prices", "viewId": "grid", "tableRef": "prices" },
  "row": { "key": "s6:Energy", "fields": { "sector": "Energy" } },
  "at": 1757433600000
}
```

A panel frequently does not hold the entity behind a row: the table may be filtered, joined, derived
and aggregated from server-side entities. `(tableRef, key)` is always well defined — every table
declares a `key`, and `VirtualTableSpecParser` **enforces** that every declared key column is in the
output schema. (An aggregate re-keys its output by its `groupBy`; **every other stage preserves the
input key** — so "a derived table's key is its groupBy" is true only of an aggregate-terminated
pipeline, and the rule to rely on is the enforced one.)

`row.fields` pairs the declared key columns with their values, because `row.key` is a
**server-internal encoding**: `Keys.composite` renders a `["sector"]` group as `s6:Energy`, and the
SQL plugin builds multi-column source keys with a `0x01` delimiter — two incompatible private
formats. A log rendering only `row.key` teaches the reader an encoding rather than a fact, and
invites a client-side parser for it. `row.fields` costs nothing at the emitter: a subscription has
no column projection, so a row carries every table column.

Two edges to specify rather than leave to an implementer: a key column **absent from the row**
(an aggregate omits a null group column, while `Keys.encode` renders it) is **omitted from
`row.fields`**, and `row.key` stays exact; a `bytes` column, which has no context representation, is
likewise omitted. `row.fields` is a best-effort *reading* of the key; `row.key` is the key.

**Resolving a row to its underlying entities is a query, not a payload.** The framework already does
this — the chart backfill reads one-shot from an aggregate's *input*, and LOCATE/RANGE run
correlated queries — and those carry their own subscription generation, which
`SUBSCRIBE_REJECT_CODE_STALE` invalidates. An event must not pretend to carry what only a query can
answer.

The panel **title** is deliberately not on the wire: a receiver titles a panel from its own catalog,
as the pick protocol already does, and a title on the wire is one more thing that can disagree.

### 3. `chrome.` is a reserved context-type namespace

The event type is **`chrome.panel.selection`**, and **`chrome.`** is reserved for context types
exactly as it already is for action ids.

The prefix must not be `fdc3.`: `MetadataValidator` accepts any `emits`/`consumes` type starting
`fdc3.` **without** consulting `contextTypes[]`, so an `fdc3.`-prefixed framework type would bypass
the reservation entirely. It must not be `org.soliscode.*` either — doc 07 advertises that as the
**app-defined** namespace, and carving a hole in it is a worse decision than taking a new prefix.

**One enforcement point.** `MetadataValidator` rejects a `chrome.`-prefixed entry in
`contextTypes[]`. That is sufficient: it already rejects an `emits`/`consumes` type that is neither
`fdc3.*` nor declared, so a type an app cannot declare is a type it cannot bind. Adding checks at
the other two sites would ship two guards that cannot fail.

Without this, an app could declare the framework's type and bind a `consumes` rule to it. That rule
would fire — consume matching is by `type` alone, and a `highlight` reaction resolves the value
against the *consuming* table's column — so **a row key from one table would be looked up as a field
value in another**. "Do not resolve this yourself" becomes a validator rule rather than a sentence.

**Ungated by `metadataVersion`**, which does not bump: this adds no metadata surface, and the
rejection cannot break an existing document — no app in the repo declares `contextTypes[]` at all,
and every `emits`/`consumes` type in the tree is `fdc3.instrument`. This follows ADR-0026's
precedent for a syntactic rule that is safe to apply unconditionally.

**Fixture.** `metadata/vectors/link-events/`, shaped like `metadata/vectors/pins/`: each case
carries a `server` expectation **and** a `client` one, run by a Java vector test and a TS one. The
two sides pin a **narrower contract on the client**, which CLAUDE.md permits explicitly: the server
*rejects at publish*; the client has no publish step and today accepts any non-empty type, so its
expectation is that it **drops** a `chrome.`-typed `emits`/`consumes` rule from the interpreted
model. Writing it as "the same rule in two languages" would be a category error.

### 4. Capability becomes a type-set intersection

`panelEmitsContext` is a boolean over the declared `emits` block, driving both the candidate list
and the pick refusal. It cannot survive this feature: with declared-emits-only, a plain table reads
"emits nothing to follow" and **the log can follow nothing it exists to observe**. (The mirror-image
horn — count the framework event and every table becomes a valid source for everything — is not
forced by the code, since the boolean reads metadata rather than runtime behaviour; the first horn
is the forcing argument.)

So capability becomes the intersection of the source's emitted types (declared ∪ `chrome.panel.*`)
with the sink's consumed types, replacing today's `emits: (panelId) => boolean`. `linkCandidates`
takes `emitsTypes(panelId)` as a function — it is asked once per candidate — and the sink's consumed
types as a *set*, since a list is built for exactly one sink; the predicate itself is exported
(`inertReasonFor`) so the pick refusal reaches its verdict by calling it rather than restating it.
The same predicate runs at **both** call sites, which must agree: the candidate list and the pick
refusal. At the pick the sink is the requesting panel, whose id the `start` message already carries,
and the app model is identical in every window, so a foreign requester's sink resolves locally.

**No new `ConsumeRule` reaction.** `reaction` is required and enumerated (`filter | resubscribe |
highlight`), all three grid overlays the log does not perform, so "the log declares consumes-only" is
not expressible in metadata. It does not need to be: capability is a *function the shell supplies*,
and for a framework panel the shell answers from the panel's own definition. So the log consumes
`chrome.panel.*` and emits nothing, by construction rather than by a synthetic declaration.

This gives "linkable in one direction" without a panel-id list: the log is offered everywhere as a
sink, and disabled **with a reason** everywhere as a source. It discharges ADR-0031's deferred
narrower rule and the **sink half** of #174. ADR-0031 deferred it on the grounds that it "needs each
side's `linking` block resolved through the window registry, which the mirror does not carry" —
that premise is **false**, and verified so: the candidate list already builds its windows from
mirror fragments (panel **ids** from remote windows) and resolves both title and capability from the
**local** model. The mirror never needed to carry a `linking` block. (#174's *overlay* half — the
pick has no disabled state — remains deferred.)

### 5. The log is an ordinary panel with a builtin view type

Not the Notifications pattern. `mountNotificationPanel` creates a portal host and nothing else; the
panel header — and with it all three link controls — exists only via `mountPanel`, and the builtin
branch of `openWith` returns before it *and before the instance-id mint*. A panel mounted that way
cannot be linked at all, and a pick cannot even start without an identity.

So the log is a `PanelModel` whose leaf declares a **builtin view type** (`sc-event-log`) that
`mountViewContent` dispatches on beside `table`/`form`/`chart`. It then takes the ordinary
`openWith` path: header, link controls, instance-id mint, `keepMounted`, panel settings — all for
free, and none of it a special case. This partially reverses ADR-0028's "framework panels never go
through `mountPanel`/`PanelHeaderBar`", deliberately, and that ADR is struck accordingly.

**The buffer lives with the panel**, fed through the panel's own `LinkCoordinator` as a consumer.
`onContext` permits exactly **one listener per panel id** (last writer wins, silently), and the
coordinator already owns that registration — a second registration from a shell-owned store would
race it with the winner decided by mount order. A ring buffer inside the panel is what the single
listener allows.

The log **keeps recording while hidden behind another tab** — the workflow this exists for — and is
`keepMounted` like every other linked panel.

**Correction, from slice 4's mutation testing.** This ADR originally stated the second fact as the
*cause* of the first. It is not. Verified against dockview-core 6.6.1: the default
`renderer: 'onlyWhenVisible'` **detaches a hidden panel's element from the DOM but never disposes its
content**, so the log records either way; `keepMounted` (`renderer: 'always'`) keeps the element
attached and merely `visibility: hidden`. The line earns its place — an attached element keeps the
grid's measured geometry, and a linked panel getting the same treatment as every other linked panel
is one rule instead of two — but the recording does not depend on it, and the e2e says so rather than
claiming a proof it does not have. Two comments elsewhere still assert the tear-down that does not
happen (`layout-controller.ts`, `app-shell.tsx`), and **charts.md's visibility gating and the table
view's 1 Hz hidden throttle are both built on that belief**: filed as #178. It does
**not** survive being closed, and that is accepted: an event log that outlives the panel would need
the multi-listener change above, which is a `@soliscode/connection` contract change this ADR
declines to make for a testing surface.

> **Amended by [ADR-0049](adr-0049-first-run-and-event-log-from-metadata.md) (#282).** ~~The
> `AppShellProps.builtinEventLog` flag~~ is REMOVED. The application enables the log in its metadata
> (`chrome.eventLog`, 1.24), role-gated and validated at publish, which answers each concern the
> paragraph below gives for the gate. The default is still off.

**Flag-gated** (`AppShellProps.builtinEventLog`, default off, on in this repo's own apps — the
dev-harness and the demo), because a builtin panel is otherwise injected into every app's catalog —
including an application author's — with no docs, no role gating and no publish validation. The
gating is about who is surprised by it, not about which app is allowed to debug: our showcase apps
have no third party to surprise, and `demo-system` is the app where the question "what does this
panel put on the bus?" comes up most, since its processes table declares no `linking` at all.

## Consequences

**Positive.** What a panel emits becomes observable, which it is not today. The non-retained class
closes a pre-existing channel leak rather than widening it. The capability intersection replaces a
boolean that was already too coarse and gives one-directional linkability without a special case.

**Negative.** `LinkBusCore` has two delivery classes where it had one. A reserved namespace is a
Java↔TS pair with the drift risk that implies, mitigated by a shared fixture. A framework panel with
a header partially reverses ADR-0028. And `client.link.broadcasts` would otherwise change meaning a
**second** time (doc 10 already carries a note explaining one change at ADR-0031), so **framework
events are excluded from that counter** — they are not broadcasts, and a counter that conflates them
would make the ADR-0031 note wrong rather than merely incomplete.

**Not addressed.** Cell-level events (#177): the grid computes the selected column id and discards
it, and recovering it changes a shared `@soliscode/components` contract. Row-level only; the payload
gains `row.columnId` later without changing what ships now. #174's overlay half likewise stays open.

## Follow-up obligations

*Docs to update*, in the slice that changes the behaviour they describe:

- [ADR-0016](adr-0016-panel-linking-fdc3-channels.md) retention bullet and
  [ADR-0031](adr-0031-direct-panel-links.md)'s "Unchanged" list — **struck in place with this ADR**,
  per `decisions/README.md`'s convention that a reader landing on the older one is never told the
  opposite of what the system does. [ADR-0028](adr-0028-panel-settings-menu.md)'s "framework panels
  are not metadata panels" likewise.
- [system/07-metadata-schema.md](../system/07-metadata-schema.md) — `contextTypes[]` and the
  `org.soliscode.*` sentence, which currently reads as though every non-`fdc3.` namespace is the
  app's. The `chrome.` reservation belongs beside it.
- [system/10-observability-and-audit.md](../system/10-observability-and-audit.md) —
  `client.link.broadcasts` explicitly EXCLUDES framework events, so the ADR-0031 meaning-change note
  there stays true rather than becoming half true.
- [components/frontend/panel-linking.md](../components/frontend/panel-linking.md) — the `LinkBus`
  interface (a second delivery method), the emit/de-dupe paragraph, and the testing notes.
- [features/panel-linking.md](../features/panel-linking.md) — T3 (retention) and T8 (broadcast and
  de-dupe) both state as universal what is now true of context-as-state only. **T9's last sentence
  is already stale from ADR-0031** ("Selecting in an unlinked panel emits nothing" — the emit gate
  was removed there); fix it in the same pass rather than generalising a sentence that is wrong.
- [components/frontend/app-shell.md](../components/frontend/app-shell.md) and
  [notification-center.md](../components/frontend/notification-center.md) — a second framework
  panel, and the first that is an ordinary hosted panel.
- [modules/client-packages.md](../modules/client-packages.md) — the bus gains a delivery class.

*Layering.* The log's grid lives in `@soliscode/components`, which may depend only on `data`,
`theme` and `protocol` — **not** `connection`, where `Context` is defined. The log view therefore
defines its own row type and is fed by app-shell; importing `Context` there fails `pnpm arch`.

## Implementation slices

Ordered so that nothing half-ships. **The framework emit must not precede the delivery class**:
routed through today's `broadcast` it would `ensure()` a channel per clicked table, de-dupe the
repeats the feature exists to show, and — worst — **retain the event and replay it on join** to the
next panel that genuinely links to that table. That is this ADR's own §1 failure, shipped to `main`
between two MRs.

1. **Reserved namespace + fixture.** Independent, and must land no later than slice 2 — once the
   type is on the wire an app could already hold a colliding declaration.
2. **The delivery class and its only caller, together**: `event()`, the `linkEvent` wire hop, the
   worker dispatch, the client proxy, **and** the framework emit from a table's user selection.
   Splitting them would ship an API with no caller and no test able to kill it (ADR-0031 slice 2's
   lesson). The emit rides `selection.onReport` — **user-origin only**; sourcing it from a
   link-origin `applyLink` would make a linked pair emit forever, and ADR-0031's cycle-inertness
   argument depends on that distinction. It fires **outside** `wireViewLinking`'s "no `linking`
   block" early return, outside the `emits.length > 0` gate, and outside the `!sel.row` return — a
   framework event needs only a key. The emit surface is **table views**; chart/form selection is
   out of scope and stated as such.
3. **Capability as a type-set intersection**, covering the candidate list and the pick refusal in
   one MR, since they must agree.
4. **The log panel**: builtin view type, catalog entry behind the flag, ring buffer via the
   coordinator.

Slice 3 must precede or accompany slice 4: after slice 2 every table emits, but `panelEmitsContext`
still reads declared emits, so a log shipped first could follow only panels that already declare
`emits` — in practice the demo watchlist and nothing else.

## Testing

Each fails when the property is removed, rather than restating it:

1. Clicking the **same row twice** yields **two** events.
2. Linking the log to a panel clicked **before** the link yields **no** event until the next click —
   the non-retained property, and the one a nonce-based design would fail.
3. Two **byte-identical** contexts (same `at`) both fan out — proving the delivery class does the
   work and `at` is not load-bearing.
4. `event()` to a channel with **no members** leaves no `ChannelState`. Requires a channel-existence
   accessor on `LinkBusCore`: `current()` returns `undefined` both when no state exists and when an
   empty one does, so a test written against today's surface is green either way.
5. An aggregated table's event renders `row.fields`; a source-scanning test asserts no client
   package parses `row.key`, in the shape of the existing `action-ids` scan.
6. The log records while **hidden behind another tab**, and its buffer is bounded — the cap evicts
   oldest and is visible in the UI rather than silent.
7. The log is offered **disabled with a reason** as a source in the by-name list, and a panel that
   consumes only `fdc3.instrument` still disables a source emitting only `chrome.panel.*` — the
   discrimination the boolean loses.
8. An app declaring a `chrome.`-prefixed `contextTypes[]` entry fails publish (server) and has the
   rule dropped from the interpreted model (client), off one fixture.
