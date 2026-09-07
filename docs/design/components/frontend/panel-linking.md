# Panel Linking (Context Channels)

**Packages**: the **worker-hosted bus core** lives in `@soliscode/connection` (the only package
that touches the SharedWorker, modules/README.md), alongside the subscription registry; the
**context model + consume→subscription translation** in `@soliscode/data`; the **header link
control** in `@soliscode/layout`; and **emit wiring + metadata interpretation** in
`@soliscode/app-shell`. No new package and no change to the client dependency graph (doc 12,
modules/README.md). The bus reuses connection's existing cross-window fan-out (the path used by
the window registry and settings bus); it **adds no SWP message** (doc 08 unchanged).

## Responsibility

The client-only context-channel mechanism (ADR-0016, [panel-linking.md](../../features/panel-linking.md)):
colored link groups, FDC3-style Context Data with **per-type** channel retention, cross-window
fan-out over the SharedWorker, echo/loop suppression, and the metadata-driven emit/consume that
turns a panel's **user-initiated** selection into a broadcast and an incoming context into a
**non-persistent subscription overlay**. The context signal never leaves the client; a consume
reaction may produce ordinary `SUBSCRIBE`/`SUBSCRIBE_UPDATE` wire traffic like any other
subscription change.

## Public interface

```ts
type ChannelId = string;                 // 'none' | 'red' | 'blue' | ... (framework palette)

interface Context {                      // FDC3 Context Data shape
  type: string;                          // 'fdc3.instrument' | 'fdc3.timeRange' | 'org.soliscode.*'
  id?: Record<string, string>;           // e.g. { ticker: 'AAPL' }
  name?: string;
  [k: string]: unknown;                  // type-specific fields
}

// The window-facing proxy (in @soliscode/connection). The worker-hosted core mirrors it with the
// calling window's id threaded through, and splits leave into `leave(windowId, panelId)` (all) +
// `leaveChannel(windowId, panelId, channel)` (one).
interface LinkBus {
  join(panelId: string, channel: ChannelId): void;     // ADDITIVE since ADR-0031 — see below
  leave(panelId: string, channel?: ChannelId): void;   // one channel, or (omitted) every one
  // The emitter NAMES its channel rather than the bus inferring it from membership: from ADR-0031 a
  // panel broadcasts on its OWN channel, which it is not a member of. Creates the channel, so a
  // source with no listeners yet still retains and the first panel to link syncs at once.
  broadcast(panelId: string, channel: ChannelId, ctx: Context, cause?: string): void;
  current(channel: ChannelId, type: string): Context | undefined; // retained latest PER TYPE
  // The callback is given the SOURCE channel — how a panel following several sources tells them apart.
  onContext(panelId: string, cb: (ctx: Context, cause: string, channel: ChannelId) => void): Unsubscribe;
}

// `join` no longer leaves the panel's prior channel: membership is a SET, because a panel may follow
// several sources at once (ADR-0031). A caller that means "switch" — the colour palette's picker —
// leaves first, explicitly. Forgetting that is not an error: the panel keeps receiving from the
// colour it was moved off, which reads as the picker being ignored.

// Selection contract (defined on PanelHostProps.selection in layout-manager.md):
//   report(sel)  panel -> host  (user-initiated selection; the host may broadcast)
//   onApply(cb)  host -> panel  (link-origin selection from a consume reaction; never re-broadcast)
//   current()    latest selection
interface SelectionEvent { rowKey?: RowKey; row?: Row; point?: unknown; }

// What app-shell wires from each view's metadata `linking` block (one shape, doc 07):
interface LinkBinding {
  emits:    EmitRule[];    // { trigger:'selection', type, fields: { '<ctxPath>': '<column>' } }
  consumes: ConsumeRule[]; // { type, reaction:'filter'|'resubscribe'|'highlight',
                           //   fields: { '<column>': '<ctxPath>' } }
}
```

## Internal design

**Bus placement and fan-out.** The bus core is owned by the SharedWorker (or the elected leader in
the fallback) inside `@soliscode/connection`, so it spans windows on the same MessagePort/
BroadcastChannel path as the window registry. The worker keeps
`channel → { contextByType: Map<type, Context>, members: Map<(windowId, panelId) → windowPort> }`.
Members key by **(windowId, panelId)**, not the panel id alone: two windows that open the *same* panel
id and join the same channel are **distinct members**, not a last-writer-wins collision (issue #58).
`windowId` is a per-load identity the client generates and sends at `start`; the worker **binds it to
that port** (not trusted per link message) and reaps the window's members when it unloads (a
`portClosing` on the window's `pagehide`; a crash is a rare leak a heartbeat would later reap). Window
code (`@soliscode/data` for consume, `@soliscode/app-shell` for emit, `@soliscode/layout` for the
control) uses a thin proxy; only connection touches the worker (modules/README.md).

**Per-type retention (T3, FDC3-correct).** Retention is **per context type**: a channel holds the
latest context of each type independently (an `fdc3.instrument` and an `fdc3.timeRange` coexist).
`join` replays each retained type to the new member at once. Retention is in-memory and ephemeral
(reset on worker restart; members re-sync on the next broadcast).

**Emit — user-initiated only (loop safety).** A panel reports user-initiated selection via
`selection.report(sel)`; link-driven selection is pushed to the panel via `selection.onApply` and
is **never re-broadcast**. App-shell broadcasts **only `report`ed (user) selections** when the panel
is on a channel. Broadcasts also carry a
**causation id**; each broadcast is stamped with its **origin (windowId, panelId)** and the window
proxy excludes only *that* panel *in that window* — so a same-id panel in another window still receives
it (issue #58) — and drops a context equal (by `type` + canonical JSON) to the retained one. Together
these make bidirectional links converge with no ping-pong even when a reaction normalizes/transforms
the selection (the reaction-induced change doesn't emit at all). A hop/TTL guard is a backstop,
asserted by test.

**Consume — non-persistent subscription overlay (T9).** Per the view's `consumes` rule for the
incoming type, the host translates context into a **link overlay** applied on top of the user's own
view state, via `@soliscode/data`:
- `filter` → effective subscription filter = `userFilter AND linkFilter` (`SUBSCRIBE_UPDATE`); the
  link filter is **never written into the panel's persisted `userFilter`/viewState**.
- `resubscribe` → a link-scoped subscription key (e.g. the chart's instrument) replacing the
  link-driven key only; the panel's own configured key is restored on unlink. (Realized as a
  membership-scoping `SUBSCRIBE_UPDATE` filter on the view's own subscription — `updateFilter(symbol=…)`,
  reverted to the unscoped subscription on unlink — not a literal tableRef/key swap; observationally
  equivalent and reuses the existing wire op.)
- `highlight` → `PanelStore` scroll-to + flash, no server change.
Leaving the channel or switching channels **clears the overlay** and restores the panel's own state.
Link overlays are not persisted; only channel membership is (below).

**Channel membership persistence (framework-owned, not viewState).** A panel's channel is
**framework-owned panel state**, conceptually `panels[panelId].framework.linkChannel` — *not* inside
the view-owned, schema-declared `viewState` (which the view may reset or reject). The current
Workspace envelope has no `panels[]` array (its per-panel `viewState` is a flat top-level map keyed by
panel id), so the implementation realizes framework state the same way: a **sibling top-level
`panelFramework` map** (`{ [panelId]: { linkChannel } }`) in the Workspace document, pruned to live
panels on save, parsed back keeping only well-formed `{ linkChannel: string }` entries (a missing or
legacy map ⇒ empty). The host calls `join`/`leave` on mount, restore, cross-window move, and link-
control changes; it survives moves and named-workspace save/restore. Retained context is not
persisted.

**Metadata shape (one canonical form).** `emits[]` and `consumes[]` use the same field-map shape:
`emits` maps context paths ← table columns (`{ "id.ticker": "symbol" }`); `consumes` maps table
columns ← context paths (`{ "symbol": "id.ticker" }`) plus a `reaction`. Context types are FDC3
(`fdc3.*`) or app-declared in a top-level `contextTypes[]` block (doc 07); publish-time validation
checks fields against the bound table schema and types against the known/declared set.

## Interactions

- [connection](connection.md): hosts the worker bus core + cross-window bridge; leader fallback.
- [data-layer](data-layer.md): consume overlays become `SUBSCRIBE_UPDATE`/link-scoped re-subscribe/
  highlight; `PanelStore` exposes selection feeding the emit path.
- [layout-manager](layout-manager.md): panel-header link control; `PanelHostProps.selection`
  contract; framework-owned `linkChannel` persistence; membership across moves.
- [app-shell](app-shell.md): interprets each view's `linking` metadata into emit/consume bindings;
  emits only on user selection; audits link/unlink (`ACTION_LOG`, doc 10).
- Metadata (doc 07): per-view `linking` block; top-level `contextTypes[]`; app-scope channel palette.

## Failure modes

- Worker restart / leader change: per-type retained context is lost; members re-sync on the next
  broadcast; each panel keeps its current overlay until then (no stale cross-panel state).
- Consume mapping references a missing field (metadata vs schema drift): caught at publish-time
  validation; at runtime an unmappable context is ignored and counted, never thrown into the panel.
- Reaction-induced emit loop: prevented by user-vs-link origin (reactions never emit) plus causation
  exclusion and de-dupe; the TTL guard bounds any residual to one no-op round (asserted by test).
- Link overlay vs user edits: the overlay composes with (never overwrites) user filters and is
  cleared on unlink — the user's saved view state is untouched.

## Performance notes

L3 (emit/consume coalesced to the rAF flush; bus is low-rate chrome traffic off the data plane),
L1 (no added wire hop for the context signal — reactions reuse normal subscriptions), R2 (bus state
is O(panels) in the worker). Emits `client.link.broadcasts` and `client.link.sources`
(doc 10). `client.link.sources` is a **distribution** of how many panels a panel follows, sampled
whenever its source set changes — not a "current followers" gauge, because links are client-side and
per-window, so the server has no single authoritative count. It carries **no dimension**: since
ADR-0031 a channel is named after a panel instance, which is unbounded and user-influenced, so the
allow-listed `{channel}` tag that once bounded this series has nothing left to allow-list.

## Testing notes

- Unit: per-type retention + replay-on-join; echo/causation suppression and de-dupe truth table;
  emit fires on `user` selection only, never on `link`-origin; overlay compose/clear on
  unlink/switch; emit/consume field mapping.
- Property: any sequence of selections across a bidirectional pair (including normalizing reactions)
  converges and never loops.
- Playwright multi-window: join red in two windows, user-select in one, assert the other re-points;
  cross-window move keeps membership; unlink restores the panel's own filter; leader-fallback parity.
- Leader-fallback parity (#58 item 3): pinned by `link-bus-parity.test.ts` in
  `@soliscode/connection` — the same bus semantics (fan-out + origin exclusion, (windowId,
  panelId) member keying, per-type retention replay, de-dupe, member reap on window close) over
  the leader-elected host and its `swp-bus` bridge, plus the leader-change contract: membership
  re-syncs through the takeover session replay; per-type retained context is deliberately lost;
  a broadcast issued before its window learns of the successor is a documented bounded loss
  (panels re-sync on the next broadcast — the Failure-modes entry above), while one issued after
  the announce survives the re-attach barrier ordered. Includes an async-delivery variant so the
  barrier is proven against deferred bus timing, not same-tick side effects.
