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
  // position (ADR-0022, catalog drag-out): dock at a group edge split or a tab-strip index —
  // the same OpenPanelPosition the actions framework references for openPanel targets.
  openPanel(panelId: string,
      opts?: { target?: GroupRef; floating?: boolean; position?: OpenPanelPosition }): PanelId;
  // OpenPanelPosition = { group: GroupRef; edge: 'left'|'right'|'top'|'bottom' }
  //                   | { group: GroupRef; tabIndex: number }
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
  regionLabel: RegionLabelAccessor;          // the region's RESOLVED name, repaint hook + claim (#132)
}

// The one source of a region's name (#132, charts.md §Where the dial's label TEXT comes from):
// built once per leaf by the panel mount and read by BOTH the framework caption and any view that
// draws the name itself, so the two renderings cannot drift. `get()` is the RESOLVED name — it
// already applies multi-view-only, declared-only and hold-last — never a raw title lookup.
interface RegionLabelAccessor {
  get(): string | undefined;                 // RESOLVED name (multi-view-only, declared, hold-last)
  onChange(repaint: () => void): Unsubscribe;// fires on a name change AND on claim/release
  claim(): Unsubscribe;                      // a view DRAWING the name holds this; release restores
}                                            // the visible band (error/placeholder must not go anonymous)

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
The host also renders the panel chrome shared by all types: title, status strip, the **link
indicator** (a read-out of the panels this one follows — panel-linking.md; the link *controls*
themselves are framework actions in the panel header, below), the icon-only **pop-out button**
(immediately left of close, #118), and the close button.

**View captions (#131, layout-and-windowing T15–T19).** When the panel's layout holds more than
one leaf, each leaf whose view DECLARED a title renders a `.sc-view-caption` band **inside its own
`.sc-panel-view` element, above the view toolbar**: `mountViewContent` already splits that element
into `toolbarHost` + `contentHost` (ADR-0019 B3b), so the caption is prepended to give the fixed
order **caption → view toolbar → content** — the name of the region sits above the actions that
operate on it, mirroring the panel header's title-then-actions reading order. Keeping the band
inside `.sc-panel-view` (never a wrapper around it) is what preserves every
`[data-sc-panel] .sc-panel-view[data-view=…]`-scoped selector, the chart's own `clientWidth`
sizing and `ResizeObserver` (both bound to the `.sc-chart` element under `contentHost`), and the
per-view resize path: the leaf is already a flex column, so a `flex: none` band simply shrinks the
content box by its own height.

**Hidden mode: when the view owns its visible label (#132, layout-and-windowing T20).** Some view
types render the region's name better than a band can — a gauge draws it on the dial face, tight
and centered (charts.md §Gauge dial label). For those the caption is **not skipped**; it renders
with the same text and the same `role="group"` + `aria-labelledby` wiring, but visually hidden, so
the region keeps an accessible name (canvas text has none) while the panel spends **zero height**
on chrome — which is the whole point of #132, so "zero height" is the contract, not an
approximation. Hiding uses the standard clip pattern (`position:absolute; width:1px; height:1px;
margin:-1px; padding:0; overflow:hidden; clip-path:inset(50%); white-space:nowrap`) rather than
`display:none` or `visibility:hidden` — both of which remove the node from the accessibility tree
and would silently undo #131. Because the node is taken out of flow, it contributes no height to
the leaf's flex column and the content host gets the full region.

Hidden mode follows a **live claim, not a view-type predicate**: a view that is actually drawing
the name calls `regionLabel.claim()` and releases it on dispose, and the caption hides exactly
while a claim is held. A type predicate would hide the band whenever the metadata said "gauge" —
including when the leaf is showing `.sc-chart-error`, the unsupported-type placeholder, or the
missing-binding message, leaving a region with no name at all in the one state where the user most
needs to know which region failed. Claiming also removes a staleness question: the mode tracks
what is on screen rather than a config field read once at mount.

The name itself comes from the single `RegionLabelAccessor` built for that leaf (charts.md §Where
the dial's label TEXT comes from), which both the caption and the view's own renderer read — the
multi-view-only, declared-only and hold-last rules live there once, so the two renderings cannot
drift apart. Everything else about the caption is unchanged:
same declared-title rule, same multi-view-only rule, same live repaint on the chrome set — a
rename updates the hidden node and the dial's canvas label on the same tick, from the same
accessor.

**Declared vs defaulted.** `ViewModel.title` becomes **optional** (`title?: string`) — undefined
*is* "not declared", so the caption predicate is the type rather than a second field that can
disagree with the first. The four diagnostic consumers (two panel-mount error strings, the chart
and form "missing binding" placeholders) read `view.title ?? view.id`, preserving today's id
fallback exactly where it was always meant to be. A blank or non-string title parses as undefined
(the interpreter's `isBlank` path), matching the server's publish rejection: never an empty band.

The band is styled inline from tokens like the rest of the shell chrome:
`--sc-color-text-secondary` text on the panel background, `--sc-font-size` and `--sc-pad` (so
compact / normal / spacious move its height with everything else), a `--sc-color-border` bottom
rule — the token every other 1px chrome rule in the shell already uses, so the caption reads as
attached to its region rather than floating over it — and
single-line ellipsis truncation with the full string in a native `title` attribute — a long name
must never grow the band and squeeze the content, nor become unreadable.

For assistive tech the leaf becomes `role="group"` + `aria-labelledby` pointing at the caption's
id, generated as `sc-view-caption:<panelId>/<viewId>` — unique because the layout controller keys
panels by id and re-activates rather than duplicating, and per-view state already addresses this
same pair. Uncaptioned leaves keep their bare-`div` semantics rather than gaining an unlabelled
group.

**Live updates (O8).** A view title is CHROME, so `model-diff` excludes it from the view
comparison (`viewContentJson`): a `METADATA_UPDATE` that only renames one classifies as
**`unchanged`**, the leaf never enters `changedViewIds`, and no `readopt` runs. That exclusion is
load-bearing, not tidiness — with `title` in the compare the rename read as a content change, ran
the leaf through `readopt`, and a view that cannot adopt it (the table view re-adopts only
specific config deltas) badged the WHOLE PANEL for reload over a word in its caption. Re-adding
`title` to that comparison reintroduces exactly that.

The caption therefore cannot ride the readopt path at all — it follows the **view toolbar's**
precedent: `mountPanel` adds a repaint callback to the toolbar-style
re-render set that the shell fires on every `[model]` change, and the callback re-reads its leaf's
declared title from the CURRENT model (by `panelId`/`viewId`) and applies text, tooltip, and
*presence* — a title added or removed adds or removes the band and re-points `aria-labelledby`
with it. It must **not** register in the `readopt` map (`registerView`): that map is keyed by
`<panelId>/<viewId>` and its registrar overwrites by key, so a second callback there would replace
the view's own `readopt` and silently kill in-place re-adoption for that leaf.

Repainting is **unconditional**, exactly like the toolbar beside it: panel chrome tracks the live
definition even for a panel badged for reload, whose *content* is deliberately still running on
the older one. The alternative — holding a badged panel's caption back — would put the two strips
in the same leaf on different definitions for no user benefit, since the reload badge is already
the signal that the content lags. A caption change alone never raises that badge.

Select the band by its class in tests; the aria id is deliberately not a usable CSS `#id`
(it contains `.` and `/`, which need escaping in a selector — `aria-labelledby` resolves through
`getElementById`, which does not).

**Tab metrics (#134).** The bridge carries SIZE as well as colour. It binds dockview's
`--dv-tabs-and-actions-container-height` to `--sc-dock-tabbar-height`, and — because dockview
hard-codes `.dv-tab { padding: 0.25rem 0.5rem }` with no variable to bind — the stylesheet also
rewrites that padding as **`padding: 0 var(--sc-dock-tab-pad-x, 8px)`**. Zeroing the VERTICAL
padding is load-bearing, not tidiness — though not because of clipping (measured: nothing below the
strip clips). `.dv-tab` is `box-sizing: border-box` and stretches to the strip, so with dockview's
4px top + 4px bottom the control row bottom-anchors onto the #107 boundary; zero vertical padding
paired with `.sc-panel-tab { height: 100% }` CENTRES it in the strip instead. The strip height IS
the vertical budget: `20px + --sc-pad`, with the 1px boundary coming out of the padding. Alongside: `.dv-default-tab-content`
loses its 4px trailing margin to the same token, `.sc-panel-tab` gains `height: 100%` (it has none
today) so the row genuinely fills the strip, and its inter-control gap reads
`--sc-dock-tab-gap`.

The padding rule is scoped to the **strip container**, not merely the theme class: dockview's
tab-overflow popover renders `.dv-tab` rows of its own and mounts them in the dockview root, outside
the strip. A theme-class-wide rule tightened those popover rows at every density — including
spacious, where density must ADD whitespace — so the popover keeps dockview's own padding.

Every bridged read carries a **literal fallback** (`35px`, `8px`, `4px`) — `@soliscode/layout` does
not depend on `@soliscode/theme`, and an unset token makes the declaration invalid at
computed-value time, which would collapse the strip to `height: auto` rather than fall back to
dockview's 35px. This is the same lesson the focus-ring rule in this stylesheet already records.

The strip's siblings are in scope for the same treatment: the **overflow dropdown**
(`.dv-tabs-overflow-dropdown-default`, stock `0.25rem 0.5rem`) appears precisely when tabs no
longer fit — the crowded case compact targets — and would clip at 24px; the tab-group chip's
padding is bindable (`--dv-tab-group-chip-padding`) and follows. One consequence worth knowing:
dockview's 3px scrollbar lane sits at the strip's bottom edge, which the 20px control now
reaches. Measured on macOS it is a true overlay (it consumes no budget); on a classic-scrollbar
platform it would take those 3px, leaving the tab content box at exactly 20px — zero clearance,
still not clipping. Accepted.

Measured on the built app (1600×950, first tab; against the 35px / 93px pre-change baseline in
theme-engine.md §Dock chrome sizing): strip **35 → 28px** at normal and **24px** at compact,
per-tab chrome **93 → 85px** normal and **73px** compact, with the close button at 20×20 and tab
text at 13px in BOTH — the invariance is the point. The horizontal
floor is the three 20px tab elements themselves (link indicator, pop-out, close = 60px — the worst
case; the indicator is absent on a tab that follows nothing, so an unlinked tab's floor is 40px); everything above it
is padding and gaps, and this slice takes those to the density ladder. Reclaiming the last 60px
would mean hiding controls behind hover on inactive tabs — an affordance change, not a whitespace
change, and deliberately out of scope.

**Guards.** `dock-theme.test.ts` pins the three new bindings AND their literal fallbacks, as it
pins the colour ones. An e2e asserts the strip height FOLLOWS a live density switch (the density
test in `theme.spec.ts` that resizes grid rows is the template), and that the #106/#107 edge
treatment still renders at 24px. Most important, because it is the principle this introduces and
nothing would otherwise catch its regression: an assertion that the 20px hit targets and the 13px
tab text are **unchanged** across densities.

**Link controls (ADR-0031, superseding the #120 channel dot).** Linking is no longer a per-tab
picker. The two controls are **framework-emitted actions** declared at global scope, so one
declaration inherits into every panel header:

- `chrome.link-panel` — a **button**, pinned into the header by default. Press it and the window
  enters pick mode; click a panel (its content or its tab) and *this* panel follows *that* one.
  Two clicks, and no header width spent on a list (#173).
- `chrome.link-panel-from-list` — a **dropdown**, `available` (the overflow menu), listing the open
  panels across all windows by title (disambiguated by window only where a title repeats; the local
  window is never suffixed). The same edge, chosen by name. It is not a fallback: it is the keyboard
  route, and the only route to a panel that is not on screen. A candidate that emits nothing is
  listed **disabled with the reason** rather than dropped; an empty list disables the control and
  says so.
- `chrome.unlink-panel` — a **button**, `available` rather than `pinned`, so it sits in the header's
  overflow menu and is promotable like any pin. It cuts every edge touching the panel, in both
  directions. `menuLocation` is load-bearing rather than decorative: a header renders its overflow
  through `buildMenu`, which omits an action declaring no menu path — so without one an unpinned
  control would be unreachable, the opposite of "available".

Both declare `visibleWhen: panel.id`, which fails closed on a surface with no panel subject (a
global action is visible to the menu bar too, and "link this panel" there has no subject).

**Tab indicator.** What survives on the tab is a **read-out, not a control**: `.sc-link-indicator`
renders a `⚯` glyph whose accessible name is `Follows X, Y` — the source titles, resolved through
the window registry mirror so a cross-window source still reads by name. It is deliberately
non-interactive, which is why the dock stylesheet no longer carries a `:focus-visible` ring for it
(the tab's remaining two controls still do). The names are the non-colour cue the channel dot's
initial glyph used to provide (Q5), and a better one: a colour had to be remembered, a title does
not. A panel's links are **framework-owned panel state**
(`panels[panelId].framework.linkSources` in the Workspace, workspaces.md) — *not* the view's
`viewState` — so they persist and survive cross-window moves; the host calls the link bus
`join`/`leave` on mount, restore, move, and link changes.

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
`movePanelToWindow` = (1) capture `{panelId, viewState, framework}` (including the panel's
`instanceId`, its `linkSources` and its `linkKept`, ADR-0050) + dock position hint, (2) close locally (store disposed,
subscription torn down), (3) send `PANEL_OPEN{...}` to the target window via the worker's window
registry channel, (4) target opens the panel, rejoins its own channel and its sources' channels,
and hydrates a fresh subscription from `viewState`. Brief re-snapshot is accepted; the panel shows the standard hydrating state.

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
- **Targets: a NEW window only.** The tab gains the pop-out control (#118: an icon-only button): in the user's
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
  readies re-send the same capture); the target opens the panel — rejoining the channels named by
  `framework.linkSources`, which is the membership the #43/#58 AC pins — and acks
  `panelAdopted{adoptId}` (idempotent: if already adopted, just re-ack). On the source's timeout
  (target died / never booted), it REOPENS the panel from the held capture (the spec'd fallback
  above) and raises a notification.
- **A target that cannot adopt REFUSES** with `panelRefused{adoptId}` (ADR-0031) rather than falling
  silent — when it has no controller yet, when it is mid-move itself, or when the capture's
  `instanceId` collides with a different panel it already hosts. Silence is indistinguishable from a
  lost ack, so the source must wait out the full timeout and then assume the panel may be alive
  there, which costs the panel its identity (below). A refusal lets the source reopen it at once,
  unchanged. Refusal and ack are mutually exclusive per `adoptId`; a source running older code
  cannot parse the variant and degrades to the timeout. A target that already hosts that panel id
  still COALESCES and acks — the deliberate merge the failure-path suite pins.
- **The capture carries the panel's identity** (`instanceId`, ADR-0031), so a move does not change
  who the panel is and the panels following it keep following it. An ADOPTION applies the carried
  id; a TIMEOUT reopen re-mints, because the captured id may be alive in a target that adopted and
  merely lost its ack, and two panels answering to one identity is the failure the identity
  prevents. Re-minting costs this panel its FOLLOWERS — nothing points at the new id — so the
  reopening window broadcasts a `cut` for the dead id, which is how those followers learn to drop
  the edge instead of pointing at nothing (ADR-0031; a window that was closed at the time picks the
  cut up from a bounded replay on rejoin).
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
registry; and "targets: a NEW window only" — any live registry window is a valid
direct-adoption target, slice 3/#118). Authority and identity are lock-based
throughout — Web Locks give race-free single-holder semantics with automatic succession (the
pattern proven by the ADR-0005 fallback), independent of which connection host is in use.

**Workspace document v2.** The envelope becomes multi-window, with per-window state scoping:

```json
{ "version": 2,
  "windows": [ { "key": "w-main",
                 "bounds": { "x": 0, "y": 0, "w": 1280, "h": 800 },
                 "layout": { /* Dockview toJSON */ },
                 "viewState": { "panel.x/view": {} },
                 "panelFramework": { "panel.x": { "instanceId": "i-7f3a",
                                                   "linkSources": ["i-91c2"] } } } ] }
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
debounced on every layout/link/view change, plus in reply to an `announce` request. A window both
**tells and asks** when it boots (#171) — it publishes its own fragment and broadcasts an
`announce`, because the two carry different things: an announce has no `savedKey`, so it says only
that somebody is asking, never who they are or what they hold. Publishing is one-way and a window
that has merely booted has had no change to publish off, so without both halves two windows stayed
invisible to each other until one happened to open, close or move a panel, and everything resolving
a peer's panel by NAME read blank until then.

A window whose document load **failed** asks but does not tell: it holds a saved key and has
restored nothing, so a fragment from it would assert that the key is empty, and a saver applies a
live fragment over the retained one. Boot paths that exit before reaching the registry — the user
opened something during the load window, no saved document, a corrupt document, a document with no
main fragment — currently do neither. Supersession is fenced by `(windowEpoch, seq)`: a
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
the shell shows a NON-MODAL prompt listing each non-live one that holds at least one **panel**
(panel count as the label detail). The saver separately PRUNES a window holding nothing at all —
see Dismiss below. The two filters differ deliberately, and the gap is a known one: a window with
no panels but surviving `panelFramework` (inert link state) is retained and never offered, so it
cannot be dismissed from the prompt either.

- **Reopen** (per window): one click = one user gesture = one popup-safe
  `window.open(url#swpRestoreKey=<key>)`. The restored window boots, loads the SHARED workspace
  document itself (no capture handoff — everything it needs is in the doc), claims its identity
  lock, restores its own fragment, and joins the registry. Its saved `key` persists; its runtime
  id is fresh.
- **Reopen all**: best-effort from one gesture; browsers may block the 2nd+ popup — blocked
  windows simply remain listed (no all-or-nothing, per the failure mode above).
- **Dismiss** (per window or all): records the tombstone — the fragment is PRUNED on the next
  save (unless the window comes alive again first). A non-main window that holds nothing at all is
  pruned the same way WITHOUT a tombstone: since #171 a secondary publishes on boot, so one opened,
  left empty and closed leaves a legitimate empty fragment, and hiding it from the prompt without
  pruning it would leave document state the user can neither see nor remove (Dismiss is reachable
  only from the prompt). "Nothing at all" is stricter than "no panels" on purpose — a closed
  window's entry can carry `panelFramework` with an empty layout, and that is what the ADR-0031
  cut/replay protocol reads while the window is away. Until reopened or dismissed a fragment
  persists untouched, so declining costs nothing.

**Cross-window tab DRAG (#102).** The drag UX over the same move transaction — the "drop-target
overlay + drag intent" sketch above, elaborated.

*Trust model first*: every participant is a same-origin window running THIS application, joined
to the same shared worker — the drag layer is UX coordination inside one trust domain, not an
authorization protocol. A `drop` request grants nothing its sender could not already do (any
window can already invoke the move seam directly — the direct-move rule is exactly that); the
`dragId` CORRELATES one drag's messages, it does not authorize. What the payloads do pin:
window identity comes ONLY from the host-stamped `fromWindowId` at delivery (never payload
content), and every payload carries the workspace registry `scope`, checked on parse — traffic
from another workspace on the same origin is ignored, same fence as fragments and moves.

- **Start**: the layout controller surfaces Dockview's `onWillDragPanel`; cross-window drag
  activates ONLY for `nativeEvent instanceof DragEvent` (HTML5 drags cross same-origin top-level
  windows; pointer/touch drags stay plain same-window Dockview). The shell mints a `dragId` and
  broadcasts `{swpDrag: 'start', scope, dragId, panelId}`. While the native drag lives, the
  source RE-broadcasts that start on a heartbeat (throttled off the continuous native `drag`
  events), MARKED `beat: true` — a renewal is payload-distinguishable from a fresh start: the
  overlay TTL below is a liveness lease the heartbeat renews, so a lease expiry means the
  source is genuinely gone or stuck, never that a healthy drag ran long. Independently, a
  panel closed mid-drag by anything else cancels the drag EVENT-DRIVEN off the layout change
  stream (clear any recorded drop first, broadcast `end`, forget the local state) — not polled,
  so there is no gap in which a close + same-id reopen is movable by the stale drag.
- **Overlays**: while a foreign drag is active every OTHER window shows a full-viewport drop
  overlay — the panel title resolved from its own catalog. Each window holds AT MOST ONE
  overlay, representing exactly one drag `{sourceWindowId, dragId}`, arbitrated by the `beat`
  mark (`overlayDecision`, unit-pinned): a start for the drag ALREADY shown renews its lease; a
  FRESH start replaces whatever is shown (latest wins — the user demonstrably began a new
  drag); a heartbeat installs only into an EMPTY slot (a window opened mid-drag still gets its
  overlay, and reinstating after a superseding drag ended is safe — same-sender FIFO ordering
  means a beat can never trail its own `end`) and NEVER replaces a different drag's overlay (a
  delayed beat from an older drag cannot retarget the slot). The overlay clears on a matching
  `end`, on lease expiry, or on the source's `windowClosed` — `dragend` is the happy-path
  cleanup, never the only one. `dragover` prevents default; `drop` hides the overlay and sends
  `{swpDrag: 'drop', scope, dragId, panelId}` point-to-point to the source. A window that is
  itself mid-move still overlays: the adoption it may receive inherits the mid-move defer and
  the source's timeout-reopen unchanged (slice 3 rules).
- **The SOURCE executes the drop** as the existing `movePanelToWindow` transaction (capture →
  close → direct `panelOpen` → ack/timeout-reopen), so every established guarantee applies
  unchanged: transactional persistence, pre-ack fragment publish, the mid-move defer, the
  in-neither-window impossibility. The capture is taken AT EXECUTION from the live panel — a
  window hosts at most one instance per `panelId`, but ids are catalog ids, NOT unique
  workspace-wide (v2 above) — so a drop can never ship stale state. A drop on a window ALREADY hosting the
  dragged `panelId` inherits the direct-move rule verbatim: the target keeps its own copy's
  state (never clobbered by the capture) and acks, the source closes its copy — the two copies
  coalesce into the target's, exactly the direct-move rule for the same choice. Validation
  is explicit and bounded: a window that never broadcast a `start` ignores drops; a drop must
  match the ACTIVE `(dragId, panelId)` (or one ended within the grace — a real drop's message
  legitimately races the `end` broadcast on an independent channel), the panel must still be
  hosted, and the sender must not be self. The first accepted drop CONSUMES the drag — later
  drops for the same `dragId` (a second overlay racing the end, a double-fired event) are
  ignored, single-consumer by construction. A drop arriving BEFORE the native `dragend` is
  recorded and executed after `dragend`, REVALIDATING hosting at execution (the acceptance-time
  check does not survive the deferral gap) — never close a Dockview tab while Dockview still
  owns the native drag cleanup — with one bounded, ACCEPTED-RISK exception: if `dragend` never
  arrives (anomalous engine loss), the fallback tick executes the recorded drop anyway; in
  that state Dockview's own dragend cleanup is equally absent, and the residual (a stale
  drag-transfer entry) clears on the next dragstart.
- **Timing constants** (pinned by a unit test, values in `window-drag.ts`): drop fallback
  250 ms < drop grace 1.5 s < heartbeat 5 s < overlay lease 15 s. The ordering is the
  contract: a recorded drop's fallback fires well inside the grace; the grace is generous for
  a worker-hop race yet expires before the first heartbeat could mask a stale drag; the lease
  survives two missed heartbeats so one dropped renewal never hides a live drag.
- **End**: the source's native `dragend` (fires after a drop OR a cancel per the HTML spec)
  broadcasts `{swpDrag: 'end', scope, dragId}` → the matching overlay hides. `dragend` targets
  the drag SOURCE NODE, and a within-window Dockview reposition DETACHES that node before it
  fires — a detached target has no propagation path, so a window-level listener alone would
  miss it and strand every overlay until lease expiry (#103). The end handler therefore binds
  per-drag to the source node itself (exactly like Dockview's own cleanup listener), with the
  window-level listener kept as the connected-case backstop; end handling is idempotent and
  `dragId`-guarded, so the double fire and a stale fire after a newer drag are inert. A drop on
  the source's own dock is otherwise a plain Dockview reposition — untouched (the within-window
  membership guard covers it).
- **Failure mode = no-op, by construction.** A `drop` message only ever originates from a real
  native drop on a live overlay; everything that can go wrong after that — the message outlives
  the grace, the source crashed (the worker silently drops routing to a dead window), the panel
  closed mid-flight, the drag was already consumed — makes the drop a NO-OP: the panel simply
  stays where it was, every window consistent. A crashed source's panels are owned by the
  fragment-retention + restore machinery above, not by the drag layer. Nothing in the drag
  layer can lose a panel; only the move transaction moves one, and its guarantees are pinned.
  Two residual risks are ACCEPTED, not open: a genuine drop whose message outlives the grace
  silently no-ops (the user re-drags), and the lost-`dragend` fallback above trades the
  Dockview-cleanup wait for liveness in an already-anomalous engine state.

**Move to an existing window (slice 3).** Moving to an existing window is the cross-window
tab-DRAG path (the drag layer above); the tab's own control is an icon-only **pop-out button**
(immediately left of close, #118) that moves to a NEW window in the user's gesture. The
`MoveTargets.moveToWindow`/`targets()`/`subscribe()` surface is retained solely for the #119
accessible move-to-existing control (no production caller today); direct adoption is e2e-covered
by drag-window.spec's real synthesized cross-window drop. **Recorded gap (#119)**: drag is now the only user-facing
move-to-existing flow — an accessible keyboard/no-drag surface (a framework panel-header
action, ADR-0019/#109 mechanism) is the follow-up. A live registry entry (a
fragment's existence implies the target's listener + layout controller are ready) is a valid
direct-adoption target. An existing target receives `panelOpen{adoptId, capture}` DIRECTLY over
`windowSend` (no `adoptReady` — liveness is registry-proven) with the same idempotent
`panelAdopted` ack and timeout-reopen as v1; fragment publishes stay suppressed on the source
until the ack, as above.

**Move to window control (slice 4, #119).** The accessible counterpart to the drag, and the
answer to "how do I put it back": there is no back. A popped-out window is a window, its panels are
peers, and the move is one transaction whichever way it runs (pinned by drag-window.spec's second
test, which drags a panel out of a secondary window into the main one and leaves its neighbour
standing). So the control is symmetric — every panel in every window offers it, and it names the
OTHER live windows rather than an origin.

- **A framework action, not a settings item.** `chrome.move-to-window` is emitted by the framework at
  **global** scope with `toolbars: {'panel-header': 'available'}` **and a `menuLocation`**. Global
  scope addresses the panel-header container (`containerInScope`: a container is addressable from a
  scope at or below it), which buys three things at once: it renders on EVERY panel header without
  being registered per panel; it is pinnable into the header strip; and its pin id is the single
  `action:global:#chrome.move-to-window` (the §7 wire grammar spells a global id `global:#name`), so
  one app-scope entry in `chrome.panel-header.pins` covers every panel rather than one per panel id.
  The `menuLocation` is **required, not decoration**: from 1.9 a header whose members carry the pin
  model renders its overflow through `buildMenu`, which keeps out any action that declares no menu
  path — without one the control would be pinnable and otherwise unreachable, which is the opposite
  of what #119 asks for.
- **Why not the gear.** The panel gear renders settings DECLARATIONS (ADR-0027/0028), and a settings
  item is pinnable in the topbar only — the surface ADR-0023 built the compact rendition for. A
  topbar pin cannot spell "move **this** panel", because the topbar has no panel; putting the control
  there would either need a panel-scoped settings pin (an ADR-0023 amendment for one affordance) or a
  control whose meaning changes with focus. The action namespace already has the scope model this
  needs.
- **`chrome.*` becomes a reserved ACTION namespace.** Settings already reserve `chrome.*`/`theme.*`/
  `dialog.*`; actions reserve only `legacy-menu:`, so today an app could declare a **panel-scoped**
  action named `chrome.move-to-window` and shadow the framework's global one outright — surface
  resolution is nearest-scope-wins. The prefix is rejected at publish (the authority) and dropped by
  the interpreter (the mirroring drop), exactly as the settings namespace is.
- **The values are live windows, resolved locally.** `ActionControl` today picks between DECLARED
  values (`choiceValues`) and SERVER-resolved ones (ADR-0029 §7's `optionsFromServer`). This is a
  third source — a framework resolver reading the registry mirror — and it lives in the shared
  dropdown-options context, NOT in `ActionControl`: the overflow menu renders its dropdowns through
  `MenuNodes`, which synthesizes its own value items and never touches `ActionControl`, so a resolver
  bolted onto the control alone would leave the menu — the primary surface here — empty. It
  deliberately does not inherit §7's semantics: there is no round trip, so no busy row, no deadline,
  no request retention, and no disable-on-empty latch.
- **Values are window ids; the presentation carries names and one separator.** A window is named by
  the panels it holds — "Main window — Prices, Watchlist", "Blotter, Orders +2", "Empty window" —
  from the registry fragment's `panelIds` plus the model's panel titles, with the `w-main` saved key
  naming the main window. Selecting by the displayed string instead is the bug this note exists to
  avoid: two windows holding the same panels would be one entry. All three renderings assume a flat
  list of strings today (the AntD `Select`, the row-inline popup, and the menu's synthesized items),
  so the choice gains a presentation-level option type — value, label, and a separator marker — with
  server-resolved strings adapted into it. The separator precedes the last item, **New window…**,
  which carries a sentinel value that cannot collide with a window id; it makes the control
  self-sufficient and gives the keyboard path to both moves, while the tab's pop-out button remains
  the pointer shortcut for the same thing.
- **The mechanism is already there, with two gaps to close.** A pick calls
  `MoveTargets.moveToWindow(panelId, windowId)` (or `moveToNewWindow` for the sentinel) — the same
  transaction the drag drop executes, with its `panelAdopted` ack and `MOVE_TIMEOUT_MS`
  reopen-in-source fallback. The panel id comes from the surface's own scope context, so a control
  pinned into `panel.prices`'s header moves that panel and no other. Two things the drag path has and
  this one would not: (a) the drop executor **revalidates that the source still hosts the panel**
  before moving, a guard that belongs inside `movePanelToWindow` rather than in one caller, since a
  menu can sit open across a close exactly as a drag can; and (b) a dropdown pick currently reaches
  only a `command` target — a framework target with a choice falls through `invokeAction` and does
  nothing — so the framework pick needs its own invocation branch.
- **Two limits worth stating.** Below metadataVersion 1.9 the action is registered and reaches no
  surface at all — the bar hides it by guard and the header by `toolbarSlot`, which keeps out any
  action with a `menuLocation` and no pin model — so this control is a 1.9 affordance, as the rest of
  ADR-0029 §5/§6 is. And a window that **crashed** rather than closed stays in the registry mirror
  (removal rides a graceful `windowClosed` broadcast), so it can still be offered: picking it is not a
  data risk — the transaction times out and reopens the panel where it was — but it is a ten-second
  wait presented as a choice, and the mirror gaining an expiry would remove the last case where that
  happens.
- **Every panel header now renders.** The action inherits into all of them, so a panel whose own view
  declares nothing gains an overflow it did not have (spacer + overflow + gear, where before there was
  spacer + gear). That is the intended consequence rather than a side effect: a panel with no
  affordances of its own is exactly where being unable to move it without a drag hurts most. ADR-0028's
  rule still holds — the control opens something.
- **The move is not audited today.** `panel.moveToWindow` and `panel.moveToWindow.adopted` are
  recorded by the client but appear in neither the server allow-list nor the shared
  `metadata/vectors/audit/action-ids-v1.json` fixture, so both bucket as `action.unknown` — a
  pre-existing gap this slice closes, since adding a second way to trigger a move that is not
  auditable would double the blind spot rather than reveal it.

**Window registry.** A Zustand store mirrored in every window, synced through the SharedWorker
(registration in [connection](connection.md) doubles as registry membership). Tracks window ids,
titles, bounds (best-effort via `moveend`/`resize`), and panel ids — powering drag-drop
adoption targeting and workspace capture. Worker port death removes a window from the registry; its
layout fragment remains in the last-saved workspace.

**Workspace serialization.** Per doc 05 — the authoritative v2 envelope is the one under
"Multi-window v2" below (`{version: 2, windows: [{key, bounds?, layout, viewState,
panelFramework}]}`; per-window state scoping, stable saved-window keys). The earlier
`windows[].windowId + shared panels` sketch is superseded by it.

Each window's `layout` is Dockview's own serialized tree referencing panel ids (each a catalog
panel); its `viewState` is view-owned, keyed `<panelId>/<viewId>` so state survives layout
edits; its `panelFramework` is framework-owned panel state the view cannot reset (the panel's
`instanceId`, its `linkSources`, its kept link values `linkKept` (ADR-0050), and its panel-scope `settings`). Only the OWNING window writes its
own entry — the saver takes every other window's map from that window's published fragment, so one
window's save can never prune another's links. Saved via `WS_PUT` by the lock-designated saver (debounced autosave on
`onLayoutChange` + named saves); restore: the main window applies its own fragment then prompts
for the rest (popup blockers require a user gesture — the v2 restore prompt below), each
reopened window applies ITS fragment and hydrates subscriptions asynchronously — interactivity
does not await data (L7/L8).

## Interactions

- [app-shell](app-shell.md): provides the panel catalog and view-`type` component map; invokes
  restore on boot; routes catalog-dialog adds and `target.openPanel` actions to `openPanel`
  (menu `open-panel` items are removed, ADR-0022).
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
- Corrupt/incompatible `dockLayout` (Dockview version migration): the controller attempts to roll a
  failed restore back (best-effort), and nothing is seeded: a saved document is never a first
  run (ADR-0049 D5). *Future work:* fall back to `defaultWorkspace`, keep `panels` so views reopen in a
  fresh tree, keep the broken document under a recovery name, and raise a notification.

## Performance notes

L7 (< 3 s interactive: restore mounts panels without awaiting data), L8 (< 10 s hydrated:
subscriptions hydrate async, measured via `client.workspace.restore_*`), C2 (20–40 panels,
4–8 windows: layout ops are O(panels), autosave debounced ≥ 2 s), R1 (closed panels release
stores promptly).

## Testing notes

View captions (#131): unit tests over the four shapes — multi-leaf + declared title ⇒ band with
`role="group"`/`aria-labelledby` wiring; multi-leaf + undeclared (and blank / non-string / null)
⇒ no band; single-leaf + declared ⇒ no band; a live title rename/add/remove ⇒ the band updates in
place with no reload badge. The cross-language `metadata/vectors/panels/` corpus gains the
title accept/reject pair, which needs its TS walker extended with a per-leaf title expectation
(`viewTitles`, `null` encoding undeclared) — today it collects only ids, directions and sizes.
The demo-system gauges e2e is the end-to-end acceptance (the two dials read "CPU" and "Memory");
the caption must not disturb the per-view chart assertions there.

Unit: serialization round-trip (layout → JSON → layout), registry reducer logic, panel host
prop wiring with stub panel types. Playwright multi-window: open/move/float/cross-window-move,
kill-target-window fallback, restore-prompt flow with popup blocking simulated. Restore-time
assertions for L7/L8 run in the perf suite against the simulator app (doc 13).
