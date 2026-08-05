# Layout Manager

**Package**: `@soliscode/layout`.

## Responsibility

Dockview integration and the windowing model: one dock tree per top-level window, the panel host
contract every view implementation mounts under, cross-window panel moves, the window registry,
and workspace serialization/restore. It is the structural layer — React-owned, low rate — between
the app shell and view implementations.

## Public interface

```ts
interface LayoutManager {
  openPanel(panelId: string, opts?: { target?: GroupRef; floating?: boolean }): PanelId;
  closePanel(panelId: PanelId): void;
  movePanelToWindow(panelId: PanelId, windowId: string): Promise<void>;
  serialize(): WindowLayout;                 // this window's dock tree + panel states
  restore(layout: WindowLayout): void;
  onLayoutChange(cb: () => void): Unsubscribe;   // feeds debounced workspace autosave
}

// The contract each leaf view implementation receives (grid, chart, form, editor, custom):
interface PanelHostProps {
  panelId: PanelId;
  view: ViewModel;                           // resolved leaf-view metadata incl. config block
  store: PanelStore;                         // created per view by the host (table/chart views)
  settings: SettingsAccessor;                // cascade-resolved, panel-scoped (settings-framework.md)
  status: PanelStatusApi;                    // set/clear status strip: live|stale|gap|error
  viewState: { get<T>(): T; set(next: unknown): void };  // view-owned, keyed <panelId>/<viewId> (Workspace)
  selection: SelectionApi;                   // panel reports user/link-origin selection (panel-linking.md)
  visibility: { visible: boolean; onChange(cb: (v: boolean) => void): Unsubscribe };
}

// Linkable panels (grid, chart, custom) report selection through this; the host maps user-origin
// selection to a context broadcast and applies consume reactions as link-origin selection.
interface SelectionApi {
  current(): SelectionEvent | undefined;
  report(sel: SelectionEvent): void;                         // panel -> host (origin: 'user')
  onApply(cb: (sel: SelectionEvent) => void): Unsubscribe;   // host -> panel (origin: 'link')
}

interface WindowRegistry {                   // Zustand store, synced via the worker
  windows: Record<string, { title: string; bounds: Bounds; panelIds: PanelId[] }>;
  openWindow(): Promise<string>;             // window.open to app-shell URL + windowId
}
```

## Internal design

**Dock tree per window.** Each top-level window hosts one Dockview instance (ADR-0008): tabbed
panels, splits, floating groups, drag between groups. Panels are registered with Dockview via a
single generic `PanelHost` frame component that mounts the panel's `layout` — an app-arranged
split tree of views — and, for each leaf view, resolves its `type` to an implementation (from the
app shell's component map) and supplies `PanelHostProps` (a single-view panel is the one-leaf
case). The user docks and resizes *panels*; the views *within* a panel are fixed by the layout.
The host also renders the panel chrome shared by all types: title, status strip, **link-group control**
(colored channel join/leave — panel-linking.md), panel header menu (panel-scope settings,
close/float/move-to-window). A panel's channel is **framework-owned panel state**
(`panels[panelId].framework.linkChannel` in the Workspace, workspaces.md) — *not* the view's
`viewState` — so it persists and survives cross-window moves; the host calls the link bus
`join`/`leave` on mount, restore, move, and control changes.

**Panel lifecycle.** `openPanel(panelId)`: look up the panel in the catalog → add a Dockview
panel and mount its `layout` → the host creates a `PanelStore` per table/chart leaf view (and
owns its `dispose()`) → each leaf view component mounts and binds. Close reverses it: unbind →
`dispose()` each view's store (which
unsubscribes via the connection layer) → remove from tree. Visibility (hidden tab, minimized
floating group) propagates through `visibility` so stores can drop to keep-alive cadence.

**Floating groups and drag.** Dockview's native floating groups and inter-group drag are used
as-is; floating-group bounds are part of the serialized layout. Dragging a tab to another
top-level window's dock is implemented as serialize → close → reopen (below) triggered by a
drop-target overlay the registry renders in each window during a cross-window drag (drag intent
broadcast via the worker).

**Cross-window panel move.** Panels cannot literally move DOM across windows, so:
`movePanelToWindow` = (1) capture `{panelId, viewState, framework}` (including
`framework.linkChannel`) + dock position hint, (2) close locally (store disposed, subscription torn
down), (3) send `PANEL_OPEN{...}` to the target window via the worker's window registry channel,
(4) target opens the panel, rejoins its link channel, and hydrates a fresh subscription from
`viewState`. Brief re-snapshot is accepted; the panel shows the standard hydrating state.

### Cross-window move v1 (elaborated 2026-08-04; #58 item 1, #34 partial)

The first implemented slice narrows the above in three explicit, documented ways (the rest of
the multi-window model — the full registry, move-to-existing-window, multi-window workspace
persistence and the restore prompt — remains #34/OQ5):

- **Transport: a generic worker-routed window message**, not a registry channel yet. The
  connection grows a point-to-point seam — `windowSend{targetWindowId, payload}` in,
  `windowMessage{fromWindowId, payload}` out — routed host-side by a **reverse `windowId → port`
  index** kept alongside the per-port binding panel-linking uses (issue #58), and therefore
  working identically over the SharedWorker and the ADR-0005 leader-fallback hosts.
  `PANEL_OPEN`/acks ride it now; registry sync rides it later. Payloads are opaque to the host
  (client-only, no SWP frame — like the link bus). **A window id is first-claim-wins**: a `start`
  claiming a windowId already live on ANOTHER port keeps its synthetic per-port fallback id
  instead (it cannot intercept the claimant's messages or its link membership); the index entry
  is freed by the full port detach. Ids are unguessable (crypto UUIDs) on both the normal and the
  adopted path, and the adoption handshake is additionally correlated by an `adoptId` nonce.
- **Targets: a NEW window only.** The panel-header menu gains "Move to new window": in the user's
  click (popup-safe — no restore-prompt problem, which is exactly OQ5's still-open concern), the
  source generates the target's window id + an `adoptId` nonce, installs its `windowMessage`
  listener and records the pending move (keyed by `adoptId`, holding the capture) BEFORE calling
  `window.open(appUrl#swpWindow=<targetId>&swpOpener=<sourceId>&swpAdopt=<adoptId>)`; a null
  return (popup blocked despite the gesture) aborts the move with the panel untouched. Then it
  captures + closes the panel locally. The target boots, registers under EXACTLY that window id
  (the connection accepts a caller-supplied id and exposes the window's own id), and — only once
  its message listener AND layout controller are ready — announces `adoptReady{adoptId}` to the
  opener, RETRYING on an interval until `PANEL_OPEN` arrives (the announce may beat nothing: the
  listener predates the open, but retry also covers a slow source). The source answers every
  `adoptReady` for a live pending move with `PANEL_OPEN{adoptId, capture}` (idempotent: duplicate
  readies re-send the same capture); the target opens the panel — rejoining
  `framework.linkChannel`, which is the membership the #43/#58 AC pins — and acks
  `panelAdopted{adoptId}` (idempotent: if already adopted, just re-ack). On the source's timeout
  (target died / never booted), it REOPENS the panel from the held capture (the spec'd fallback
  above) and raises a notification.
- **Move persistence is transactional.** Workspace autosave is SUSPENDED while a move is pending:
  the panel's removal is committed (autosave resumed + scheduled) only on `panelAdopted`; a
  timeout reopens the panel and then resumes autosave — so a source crash mid-move can lose at
  most the move, never the panel (the last saved workspace still contains it).
- **Adopted windows are ephemeral in v1.** A `#swpWindow` window skips the ENTIRE boot layout
  path — workspace restore AND first-run default seeding — and suppresses workspace autosave; it
  hosts only adopted panels. The persisted document is still single-window, and a secondary
  window autosaving would clobber the primary's layout. Closing OR reloading a secondary window
  loses its adopted panels (the reload cannot re-adopt — the capture is gone). This is the
  documented interim until the multi-window workspace schema + restore UX land (#34; the
  restore-prompt-vs-popup-blocker decision is OQ5's M3 usability pass and is NOT resolved here).

### Multi-window v2 (elaborated 2026-08-04; #34, resolves OQ5)

Supersedes the v1 narrowings above ("ephemeral adopted windows" — secondaries persist via the
registry; and "targets: a NEW window only" — the move picker lists live registry windows,
slice 3). Authority and identity are lock-based
throughout — Web Locks give race-free single-holder semantics with automatic succession (the
pattern proven by the ADR-0005 fallback), independent of which connection host is in use.

**Workspace document v2.** The envelope becomes multi-window, with per-window state scoping:

```json
{ "version": 2,
  "windows": [ { "key": "w-main",
                 "bounds": { "x": 0, "y": 0, "w": 1280, "h": 800 },
                 "layout": { /* Dockview toJSON */ },
                 "viewState": { "panel.x/view": {} },
                 "panelFramework": { "panel.x": { "linkChannel": "red" } } } ] }
```

`key` is a stable per-saved-window identity (`w-main` for the main window; a UUID minted when a
secondary first persists) — NOT the runtime `windowId`, which is per-load. `viewState` and
`panelFramework` are scoped PER WINDOW (not flat): panel ids are NOT unique workspace-wide —
two windows may open the same catalog panel independently (the link bus already keys members by
`(windowId, panelId)` for exactly this reason), and per-window scoping means their states never
collide in the document. A v1 document (or a legacy bare layout) parses as a one-window v2
under `w-main`; a v3+ parses null (start fresh), the existing one-direction-forgiving rule.

**Window identity locks.** Every window role is a Web Lock claim, so duplicates are impossible
by construction, with no announce round-trips. Lock names are scoped
`swp:<appId>:<workspaceId>:…` — Web Locks are origin-wide, and two same-origin apps (or two
workspaces) must not contend:

- `swp:<app>:<ws>:window:<key>` (exclusive, `ifAvailable`): held by the ONE live window
  embodying that saved window. A NORMAL boot tries the `w-main` claim: granted ⇒ it IS the main
  window (restore `w-main`, show the prompt); denied ⇒ another main is live — boot as an EMPTY
  scratch secondary (fresh minted key, no restore, no prompt, no default seeding). A
  `#swpRestoreKey` boot claims its key: denied ⇒ that saved window is already open — boot
  scratch (the prompt also disables a window's Reopen button once clicked; the lock is the
  backstop). **While holding the claim, the window mints its `windowEpoch`** — the persisted
  per-key incarnation counter (the ADR-0005 epoch pattern: read `swp.window.epoch.<key>`+1,
  write back; only a lock holder writes ⇒ monotonic) — so fragment consumers can fence stale
  incarnations, not just stale sequence numbers.
- `swp:<app>:<ws>:saver` (exclusive, queued): THE SAVER. Every window requests it and waits;
  the holder is the only window that runs `WS_PUT`. **On accession the new saver re-loads the
  latest saved document before its first save** (a restored/scratch secondary only ever parsed
  its own fragment — the retained fragments of not-live windows must come from the document,
  not its memory). When the holder closes — main or not — the next grantee takes over saving
  seamlessly, so **secondaries outliving the main keep persisting** (this closes the OQ5
  residual; no "saving stops" limitation).

**Window registry.** App-shell-level, riding a new connection fan-out —
`windowBroadcast{payload}` delivered to every OTHER window as `windowMessage` (the broadcast
sibling of `windowSend`: opaque payload, no SWP frame, identical over the SharedWorker and
ADR-0005 fallback hosts; connection.md lists both). Each window publishes its **fragment** —
`{savedKey, windowEpoch, seq, panelIds, layout, viewState, panelFramework, bounds}` —
debounced on every layout/link/view change, plus in reply to an `announce` request (sent by a
newly-acceded saver to warm its mirror). Supersession is fenced by `(windowEpoch, seq)`: a
receiver keeps the fragment with the higher epoch, or the higher seq within an epoch — a
DELAYED fragment from a dead incarnation can never replace the live one (the raw
runtimeWindowId proves nothing about order; the lock-minted epoch does).
`bounds` are advisory (sampled opportunistically; `window.open` placement is best-effort and
browsers may ignore it — never promised). A window's death (`windowClosed` broadcast on
pagehide, or lock release observed by the saver's next merge) removes it from the LIVE registry
only — its fragment persists in the saved document, so a crashed window is restorable. A window
with a move PENDING (v1 rules) suppresses its fragment publish exactly as it suppresses
autosave — a merge can never observe "removed from source, not yet adopted by target".

**Saving.** The saver merges: its own fragment + the latest live fragment per savedKey + the
RETAINED fragments of saved-but-not-live windows, minus dismissed ones. Dismissal is a tombstone
on a NON-LIVE key (the prompt only lists non-live windows); a live publish for a tombstoned key
clears the tombstone (the window demonstrably exists again — persist it). The merge is
dirty-flag driven: a fragment or dismissal landing while a `WS_PUT` is in flight queues a
follow-up save — last writer within the saver, and only ever ONE saver by lock.

**Restore (the OQ5 decision — the provisional default, implemented).** On boot the main window
restores its own fragment immediately (L7/L8 unchanged). If the document lists other windows,
the shell shows a NON-MODAL prompt listing each non-live one (panel count as the label detail):

- **Reopen** (per window): one click = one user gesture = one popup-safe
  `window.open(url#swpRestoreKey=<key>)`. The restored window boots, loads the SHARED workspace
  document itself (no capture handoff — everything it needs is in the doc), claims its identity
  lock, restores its own fragment, and joins the registry. Its saved `key` persists; its runtime
  id is fresh.
- **Reopen all**: best-effort from one gesture; browsers may block the 2nd+ popup — blocked
  windows simply remain listed (no all-or-nothing, per the failure mode above).
- **Dismiss** (per window or all): records the tombstone — the fragment is PRUNED on the next
  save (unless the window comes alive again first). Until reopened or dismissed a fragment
  persists untouched, so declining costs nothing.

**Move to an existing window (slice 3).** The move control lists live registry entries (a
fragment's existence implies the target's listener + layout controller are ready) alongside
"New window". An existing target receives `panelOpen{adoptId, capture}` DIRECTLY over
`windowSend` (no `adoptReady` — liveness is registry-proven) with the same idempotent
`panelAdopted` ack and timeout-reopen as v1; fragment publishes stay suppressed on the source
until the ack, as above.

**Window registry.** A Zustand store mirrored in every window, synced through the SharedWorker
(registration in [connection](connection.md) doubles as registry membership). Tracks window ids,
titles, bounds (best-effort via `moveend`/`resize`), and panel ids — powering the "move to
window" menu and workspace capture. Worker port death removes a window from the registry; its
layout fragment remains in the last-saved workspace.

**Workspace serialization.** Per doc 05 — the authoritative v2 envelope is the one under
"Multi-window v2" below (`{version: 2, windows: [{key, bounds?, layout, viewState,
panelFramework}]}`; per-window state scoping, stable saved-window keys). The earlier
`windows[].windowId + shared panels` sketch is superseded by it.

Each window's `layout` is Dockview's own serialized tree referencing panel ids (each a catalog
panel); its `viewState` is view-owned, keyed `<panelId>/<viewId>` so state survives layout
edits; its `panelFramework` is framework-owned panel state the view cannot reset (currently
`linkChannel`). Saved via `WS_PUT` by the lock-designated saver (debounced autosave on
`onLayoutChange` + named saves); restore: the main window applies its own fragment then prompts
for the rest (popup blockers require a user gesture — the v2 restore prompt below), each
reopened window applies ITS fragment and hydrates subscriptions asynchronously — interactivity
does not await data (L7/L8).

## Interactions

- [app-shell](app-shell.md): provides the panel catalog and view-`type` component map; invokes
  restore on boot; routes menu `open-panel` items to `openPanel`.
- [connection](connection.md): window registration, registry sync, cross-window messages.
- [data-layer](data-layer.md): PanelStore creation/disposal per view.
- [settings-framework](settings-framework.md): builds the panel-scoped `SettingsAccessor`.
- Protocol: `WS_GET/WS_PUT/WS_LIST` for workspaces; `ACTION_LOG` events for panel
  open/close/move (doc 10 capture list).

## Failure modes

- Restore references a removed view (breaking metadata change): panel renders the "reload panel"
  placeholder instead of the type component; layout intact.
- Popup blocked during restore: prompt lists unopened windows; their panels stay pending, the
  rest of the workspace proceeds (no all-or-nothing restore).
- Cross-window move target dies mid-move: reopen falls back to the source window (the serialized
  capture is held until the target acks).
- Corrupt/incompatible `dockLayout` (Dockview version migration): fall back to default workspace,
  keep `panels` map so views reopen in a fresh tree; raise a notification.

## Performance notes

L7 (< 3 s interactive: restore mounts panels without awaiting data), L8 (< 10 s hydrated:
subscriptions hydrate async, measured via `client.workspace.restore_*`), C2 (20–40 panels,
4–8 windows: layout ops are O(panels), autosave debounced ≥ 2 s), R1 (closed panels release
stores promptly).

## Testing notes

Unit: serialization round-trip (layout → JSON → layout), registry reducer logic, panel host
prop wiring with stub panel types. Playwright multi-window: open/move/float/cross-window-move,
kill-target-window fallback, restore-prompt flow with popup blocking simulated. Restore-time
assertions for L7/L8 run in the perf suite against the simulator app (doc 13).
