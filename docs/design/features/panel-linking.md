# Panel Linking

**Phase:** MVP (selection context); Phase 2 (action intents, more context types); Phase 3 (external FDC3/OpenFin bridge)

## Summary

Panels can be joined into **colored link groups** ("channels") so they share interaction context —
primarily **selection** (pick an instrument in a watchlist; the linked chart and blotter follow).
Channels and their payloads mirror **FDC3** (User Channels + Context Data), so the in-app feature
and the Phase-3 desktop-interop bridge use one model (ADR-0016). The **context signal is
client-only** — it rides the SharedWorker bus, adds **no SWP message**, and is never server-routed;
a linked panel's *reaction* applies a non-persistent overlay on its normal subscription (which may
produce ordinary `SUBSCRIBE`/`SUBSCRIBE_UPDATE` traffic, like any view change). Architecture:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) (panel linking);
component: [../components/frontend/panel-linking.md](../components/frontend/panel-linking.md).

## User stories

- As a trader, I put my watchlist, chart, and blotter on the **red** link group; selecting AAPL
  in the watchlist swings the chart and blotter to AAPL instantly — across my three monitors.
- As a trader, I keep a second watchlist + chart on **blue** so the two pairs don't interfere.
- As a user, I join a panel to a group and it immediately shows the group's current selection,
  without my having to re-click.
- As an app author, I declare in metadata that a watchlist emits the selected symbol and a chart
  consumes it — and linking works with no client code.

## Functional behavior

### Channels (link groups)

- T1. A fixed palette of named, colored channels (framework default: 6 — e.g. red, orange, yellow,
  green, blue, purple) plus **None** (unlinked, the default). The set and labels are framework
  settings, overridable at app scope.
- T2. A panel joins **one** channel at a time via the **link control in its panel header**
  ([layout-and-windowing.md](layout-and-windowing.md) T5) — a compact dot trigger (#120):
  clicking the dot drops down the channel list; choosing a color joins, choosing None unlinks.
  The dot carries a non-color cue in every state (the channel's initial glyph when linked; a
  hollow strong-ring when unlinked), and the current channel's name is in the tooltip and the
  control's announced value. Mechanism + visual contract:
  [components/layout-manager](../components/frontend/layout-manager.md) §panel chrome.
- T3. **Context retention (per type)**: a channel holds the latest context of **each type**
  independently (FDC3 current-context is type-aware — an instrument and a time-range coexist).
  Joining a channel immediately delivers each retained type to the joining panel (so it syncs at
  once); leaving stops delivery. Retained context is in-memory and ephemeral (not persisted).
- T4. Channel membership is **framework-owned panel state** (`panels[panelId].framework.linkChannel`
  in the Workspace, workspaces.md) — *not* the view's `viewState` — saved/restored with the
  Workspace and preserved across cross-window moves; on restore a panel rejoins its channel and
  re-syncs from the channel's retained context (or the next broadcast).

### Context (the shared payload)

- T5. Context is **FDC3 Context Data**: a typed object `{ type, ...fields }`. MVP standard type:
  `fdc3.instrument` (id: ticker/ISIN/FIGI). The model is open — apps declare custom types in a
  top-level `contextTypes[]` metadata block (`org.soliscode.*`); Phase 2 adds `fdc3.timeRange`,
  filter/scope, position/order/portfolio (all canonical FDC3 casing).
- T6. A **broadcast** sets the channel's context **for that type** and fans out to every other panel
  on the channel (in any window). A panel never receives its own broadcast (origin exclusion);
  a context equal to the channel's retained one for that type is de-duplicated.

### Emitting context

- T7. A view declares what it **emits** in metadata: the trigger (MVP: **user** row/point
  selection), the context `type`, and a field map from the selected row to context paths
  (`{ "id.ticker": "symbol" }`). Selecting in an unlinked panel emits nothing.
- T8. Selection is a first-class panel concept reported through the panel host's `SelectionApi`
  (grid row selection, [tables.md](tables.md) T15; chart point selection), tagged `user` or `link`.
  **Only `user`-origin selection emits** — a selection changed by a consume reaction (`link`
  origin) never re-broadcasts (loop safety, T11).

### Consuming context

- T9. A view declares how it **consumes** each context type: a reaction of **filter**, **resubscribe**
  (link-scoped key, e.g. switch the chart's instrument), or **highlight** (scroll-to + flash). A
  consume reaction is a **non-persistent overlay** over the user's own view state — `filter`
  composes as `userFilter AND linkFilter`; the link's filter/key is **never written into the
  panel's saved `viewState`**. Reactions use the existing data-layer subscription path
  ([data-layer.md](../components/frontend/data-layer.md)); no new server protocol.
- T10. Consumption is **opt-in via channel membership** — a panel reacts only while linked.
  **Leaving the channel or switching channels clears the overlay** and restores the panel's own
  state. A view that declares no consumer for a type ignores it. Reactions are coalesced to the rAF
  flush so rapid selection changes stay within L3.
- T11. **No reaction-driven loops**: because only user selection emits and reactions carry `link`
  origin, a bidirectional link converges without ping-pong even when a reaction normalizes the
  selection; origin exclusion + causation tagging + de-dupe are the backstops.
- T12. **Intents (Phase 2)**: opening a view from a selection (FDC3 `raiseIntent`, e.g. ViewChart)
  is a **separate Desktop-Agent operation**, not a field on a context — deferred with the intents
  resolver surface.

### Cross-window and lifecycle

- T13. Linking works across all top-level windows: the channel bus core is hosted in the
  SharedWorker (the cross-window path used by the settings bus and window registry, ADR-0005), so
  a red panel in window 1 and a red panel in window 2 share context. In the no-SharedWorker
  fallback the elected leader carries the bus (behavior identical to the user).
- T14. Closing or unlinking a panel removes it as a consumer immediately and clears its overlay; a
  moved panel ([layout-and-windowing.md](layout-and-windowing.md) T9) keeps its channel membership
  across the move (framework-owned panel state).

## Non-functional notes

- L3 (selection/reaction work is debounced to rAF and never blocks input), L1 (reactions re-use
  the normal subscribe path; no added wire hop for the linking signal itself), R2 (bus traffic is
  low-rate chrome coordination, off the data plane). Q4 (link/unlink and context-driven
  re-subscribes are audited user actions, doc 10). Q5 (the header link control is keyboard- and
  screen-reader-accessible; channel color is never the only cue — the dot bears the channel's
  initial glyph when linked and a distinct hollow shape when unlinked (#120), and the announced
  value names the channel).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): a per-view `linking` block
with `emits[]` (trigger, context `type`, `fields` map context-path ← column) and `consumes[]`
(context `type`, `reaction`, `fields` map column ← context-path) — one canonical shape shared by
the TS bindings; plus a top-level `contextTypes[]` declaring any app-defined custom types. Channel
palette/labels are framework settings overridable at app scope. Channel **membership** is
framework-owned panel state in the Workspace (`panels[p].framework.linkChannel`), not view
`viewState` and not the Application Definition. Validated at publish time: emitted/consumed fields
exist on the bound table schema, and context types are FDC3-standard or declared in `contextTypes[]`.

## Out of scope

- FDC3 **Intents**/action triggers and the intent resolver (Phase 2).
- The external **FDC3 / OpenFin / Interop.io** bridge exposing channels to other desktop apps
  (Phase 3) — the internal model is built to map onto it.
- High-frequency **hover/highlight** broadcasts (hover stays a local transient effect, never a
  channel broadcast).
- Programmatic multi-channel membership per panel (FDC3 App Channels) — possible later for
  metadata-wired linking, not the user-facing link control.
