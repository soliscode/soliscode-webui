# Panel Linking

**Phase:** MVP (selection context); Phase 2 (action intents, more context types); Phase 3 (external FDC3/OpenFin bridge)

## Summary

A panel can be **linked directly to the panel it receives context from** — pick an instrument in a
watchlist and the chart and blotter you pointed at it follow. A link is a **directed edge** the user
draws from the panel that will *receive*: press its **Link to** button, click the source, and it
follows. Choosing the source **by name** from a list does the same thing, from the header's overflow
menu. A panel may follow several sources, and be the source for several panels.

Payloads mirror **FDC3 Context Data**, and a link is an FDC3 **App Channel** named after the source
panel — so the in-app feature and the Phase-3 desktop-interop bridge still use one model
(ADR-0016 as amended by ADR-0031). The **context signal is client-only**: it rides the SharedWorker
bus, adds **no SWP message**, and is never server-routed; a linked panel's *reaction* applies a
non-persistent overlay (unless a `resubscribe` rule keeps it, T12) on its normal subscription (which may produce ordinary
`SUBSCRIBE`/`SUBSCRIBE_UPDATE` traffic, like any view change). Architecture:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) (panel linking);
component: [../components/frontend/panel-linking.md](../components/frontend/panel-linking.md).

> **Replaces colored link groups.** Until ADR-0031 a panel joined one of six colored channels and
> everything on that colour shared context symmetrically. A colour is an indirection: to answer
> "where does this chart get its symbol from?" you had to read a dot, remember the colour, and go
> looking for the other panels wearing it — and at 20–40 panels, six colours cannot keep unrelated
> relations apart. Colour membership in existing saved workspaces is **lost**; panels come back
> unlinked and the two or three relations a user relies on are re-drawn directly.

## User stories

- As a trader, I link my chart and blotter to my watchlist; selecting AAPL in the watchlist swings
  both to AAPL instantly — across my three monitors.
- As a trader, I keep a second watchlist + chart linked to each other, and the two pairs do not
  interfere: there is no shared colour for them to collide on.
- As a trader, I link a blotter to **both** a watchlist and a chart, and it follows whichever I
  touched last.
- As a user, I link a panel and it immediately shows what its source currently has selected, without
  my having to re-click.
- As a user, I can see what a panel follows without opening anything: its tab says so.
- As a user, I can cut every link on a panel at once when I want it to stop moving.
- As an app author, I declare in metadata that a watchlist emits the selected symbol and a chart
  consumes it — and linking works with no client code.

## Functional behavior

### Links (directed edges)

- T1. Every panel implicitly owns a context channel and broadcasts its **user-initiated** selection
  on that channel only. Linking means *subscribing* to another panel's channel, so a panel never
  broadcasts into a channel it listens to — a mutual pair cannot ping-pong at all, rather than
  being suppressed after the fact.
- T2. A panel is linked from the **`Link to` button in its panel header** — pinned by default.
  Pressing it enters **pick mode**: click the panel this one should follow, and the edge is drawn.
  Picking **by name** is the same edge from a list of every open panel across all windows,
  disambiguated by window only where a title repeats; that list is a separate action in the header's
  overflow menu, and it is both the keyboard route and the only route to a panel that is not on
  screen. A candidate that cannot help **this** sink — it emits nothing, or emits only types this
  sink does not consume (ADR-0032 §4) — is shown **disabled with the reason** rather than hidden: a
  panel the user can see, absent with no explanation, is worse than one that says why it would not
  help. The pick refuses the same candidates, with the same reason, where the click happened. `Unlink` sits in the same overflow menu and cuts **every** edge touching the
  panel — the sources it follows and the panels following it — so the panel is genuinely inert
  rather than still driving three others.
- T2a. **Panel events** (ADR-0032). A table view reports that a user acted on a row — panel, view,
  table, row key and a reading of that key's columns — **independently of any declared `emits`**, so
  a panel an app has wired for nothing is still observable. These are events, not state: they repeat,
  they are ordered, they are retained by nothing and replayed to nobody. They ride a reserved
  `chrome.` context type an app may not declare, so no app reaction can bind to one.
- T2b. **The panel-event log** (ADR-0032 §5) — a framework panel, **off by default** and enabled per
  application in its metadata (`chrome.eventLog`, optionally role-gated, 1.24, ADR-0049; this repo's
  dev-harness and demo apps turn it on). It follows other panels
  like any sink and lists what arrives, newest first: time, source panel, context type, view, table
  and payload. It lists **both** delivery classes, which is the point — seeing a declared
  `fdc3.instrument` land beside the framework event is what separates "the source never emitted" from
  "the sink's reaction did not match", and those are indistinguishable from outside today. It is an
  ordinary panel (header, link controls, instance id, keep-alive, settings), consumes by construction
  and emits nothing, so it is offered everywhere as a sink and disabled everywhere as a source. Its
  buffer is bounded and the cap is shown, not silent; it does not survive the panel being closed.
- T3. **Context retention (per type)**: a panel's channel holds the latest context of **each type**
  independently (FDC3 current-context is type-aware — an instrument and a time-range coexist), and
  retains even with no followers. Linking delivers each retained type at once, so a new link syncs
  immediately; unlinking stops delivery. Retained context is in-memory and ephemeral (not persisted).
  **Panel events (T2a) are exempt** — nothing retains them, so a new link syncs no history.
- T4. Links are **framework-owned panel state** (`panels[panelId].framework.linkSources` in the
  Workspace, workspaces.md) — *not* the view's `viewState` — saved/restored with the Workspace and
  preserved across cross-window moves. An edge names a panel **instance id** rather than a
  `(window, panel)` pair, which is what lets it survive a move: panel ids repeat across windows, and
  a position-based reference would be invalidated by the drag itself.
- T5. **Fan-in**: when two sources emit the same context type, the most recent arrival wins.
  Unlinking one source falls back to what the remaining ones said, rather than clearing.
- T6. An edge naming a panel that is not open is **inert, not an error** — the normal state
  mid-restore, and after a window is closed. A link lives exactly as long as both its endpoints live
  in the saved workspace, so closing a source *window* does not break it; closing the *panel* does.

### Context (the shared payload)

- T7. Context is **FDC3 Context Data**: a typed object `{ type, ...fields }`. MVP standard type:
  `fdc3.instrument` (id: ticker/ISIN/FIGI). The model is open — apps declare custom types in a
  top-level `contextTypes[]` metadata block (`org.soliscode.*`); Phase 2 adds `fdc3.timeRange`,
  filter/scope, position/order/portfolio (all canonical FDC3 casing).
- T8. A **broadcast** sets the emitting panel's channel context **for that type** and fans out to
  every panel that follows it (in any window). A panel never receives its own broadcast (origin
  exclusion); a context equal to the retained one for that type is de-duplicated — a panel EVENT
  (T2a) is not, because two identical clicks are two events. A panel only ever
  broadcasts on its OWN channel, so "everyone else on the channel" is exactly its followers.

### Emitting context

- T9. A view declares what it **emits** in metadata: the trigger (MVP: **user** row/point
  selection), the context `type`, and a field map from the selected row to context paths
  (`{ "id.ticker": "symbol" }`). A panel broadcasts on its OWN channel whether or not anyone follows
  it (ADR-0031 removed the unlinked gate; the bus retains so the first follower syncs at once), and
  since ADR-0032 a table view also emits a framework panel event with no declaration at all.
- T10. Selection is a first-class panel concept reported through the panel host's `SelectionApi`
  (grid row selection, [tables.md](tables.md) T15; chart point selection), tagged `user` or `link`.
  **Only `user`-origin selection emits** — a selection changed by a consume reaction (`link`
  origin) never re-broadcasts (loop safety, T13).

### Consuming context

- T11. A view declares how it **consumes** each context type: a reaction of **filter**, **resubscribe**
  (link-scoped key, e.g. switch the chart's instrument), **highlight** (scroll-to + flash), or
  **parameter** (ADR-0033 — writes a `record` view's declared params, which scope its subscription;
  see T11a). The first three are overlays over the view's own data; `parameter` is not, which is why
  its `fields` map reads *param* ← context-path rather than *column* ← context-path. A
  consume reaction is a **non-persistent overlay** (a `resubscribe` rule may keep it, T12) over the user's own view state — `filter`
  composes as `userFilter AND linkFilter`; the link's filter/key is **never written into the
  panel's saved `viewState`**. Reactions use the existing data-layer subscription path
  ([data-layer.md](../components/frontend/data-layer.md)); no new server protocol.
- T11a. **View parameters** (ADR-0033, metadataVersion 1.11). A `record` view — one row of a table as
  label/value pairs — declares `params`: named state that scopes its subscription. One slot, written
  by a `parameter` reaction and (from 1.12) by a control, and read back by that control, so "the link
  moves the control" is not wiring but what one piece of state does. A param is **source-agnostic**:
  cutting the link leaves the record on screen, and the value persists in `viewState` across a
  reload, where a replayed context overwrites it. From **1.12** a param may declare a **dropdown**
  whose choices come from a table column, bounded and ordered as the app declares; it renders the
  param's value and writes it, and the current value is always among its options even when the
  bounded list does not contain it — otherwise a link outside the list would leave the control blank
  while the record showed the row. With any param unset the view subscribes to nothing
  and says so; four states — nothing selected, loading, found, no longer available — because
  streaming makes "no rows" ambiguous and a param change must clear the previous row rather than show
  it under the new value.
- T12. Consumption is **opt-in per edge** — a panel reacts only to the sources it follows.
  **Cutting an edge drops that source's contribution to the overlay**: with other sources still
  linked the overlay falls back to what they last said (T5), and with none left it clears and the
  panel's own state is restored — unless a `resubscribe` rule declares `onUnlink: "keep"` (1.25,
  [ADR-0050](../decisions/adr-0050-kept-link-context.md)): then the panel goes on showing the context
  it last showed, and keeps it across a reload, until a context from a source replaces it. A view that declares no consumer for a type ignores it. Reactions
  are coalesced to the rAF flush so rapid selection changes stay within L3.
- T13. **No reaction-driven loops**: because only user selection emits and reactions carry `link`
  origin, a bidirectional link converges without ping-pong even when a reaction normalizes the
  selection; origin exclusion + causation tagging + de-dupe are the backstops.
- T14. **Intents (Phase 2)**: opening a view from a selection (FDC3 `raiseIntent`, e.g. ViewChart)
  is a **separate Desktop-Agent operation**, not a field on a context — deferred with the intents
  resolver surface.

### Cross-window and lifecycle

- T15. Linking works across all top-level windows: the channel bus core is hosted in the
  SharedWorker (the cross-window path used by the settings bus and window registry, ADR-0005), so a
  panel in window 2 can follow one in window 1 — pick mode raises its overlay in every window, and
  the by-name list is drawn from the live window registry rather than from the local dock. In the
  no-SharedWorker fallback the elected leader carries the bus (behavior identical to the user).
- T16. Closing or unlinking a panel removes it as a consumer immediately and clears its overlay
  (unlinking keeps it for a `resubscribe` rule that declares `keep`, T12); a
  moved panel ([layout-and-windowing.md](layout-and-windowing.md) T9) keeps its edges across the
  move, in **both** directions — it still follows its sources and its followers still follow it,
  because an edge names an instance id and the move carries that id (T4). The one case that cannot
  be carried is a **refused adoption**, where the target re-mints the identity: the framework then
  broadcasts a `cut` so the panels that were following the old identity drop the dead edge instead
  of silently pointing at nothing, and a window that was offline when the cut was issued learns of
  it on rejoin (a bounded replay, ADR-0031).

## Non-functional notes

- L3 (selection/reaction work is debounced to rAF and never blocks input), L1 (reactions re-use
  the normal subscribe path; no added wire hop for the linking signal itself), R2 (bus traffic is
  low-rate chrome coordination, off the data plane). Q4 (link/unlink and context-driven
  re-subscribes are audited user actions, doc 10). Q5 (linking is keyboard- and
  screen-reader-accessible: pick mode is a pointer gesture, so the **by-name list** in the panel
  header's overflow menu is the keyboard route and is arrow-reachable there; the tab's link
  indicator NAMES what a panel follows rather than encoding it in a colour, which is a better
  non-colour cue than the channel dot it replaced, since a name need not be remembered).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): a per-view `linking` block
with `emits[]` (trigger, context `type`, `fields` map context-path ← column) and `consumes[]`
(context `type`, `reaction`, `fields` map column ← context-path, and from 1.25 `onUnlink`, `keep` or
`clear`, ADR-0050) — one canonical shape shared by
the TS bindings; plus a top-level `contextTypes[]` declaring any app-defined custom types. **Links**
are framework-owned panel state in the Workspace (`panels[p].framework.linkSources`, naming source
panel INSTANCES), not view `viewState` — a user draws them. The one exception is a first run: an app
may declare `defaultWorkspace.links` (1.24, ADR-0049) so its first-run layout lands already wired;
they are seeded once and are the user's from then on. Validated at publish time: emitted/consumed fields
exist on the bound table schema, and context types are FDC3-standard or declared in `contextTypes[]`.

## Out of scope

- FDC3 **Intents**/action triggers and the intent resolver (Phase 2).
- The external **FDC3 / OpenFin / Interop.io** bridge exposing channels to other desktop apps
  (Phase 3) — the internal model is built to map onto it.
- High-frequency **hover/highlight** broadcasts (hover stays a local transient effect, never a
  channel broadcast).
- Metadata-DECLARED links beyond the first-run seed: an app author says what a view emits and
  consumes, and the user says what follows what. (Programmatic multi-source membership is no longer
  out of scope — it is the model.) Possible later for
  metadata-wired linking, not the user-facing link control.
