# ADR-0031 — Direct Panel-to-Panel Links (Replacing User-Facing Color Channels)

**Status**: Accepted
**Amended by** [ADR-0049](adr-0049-first-run-and-event-log-from-metadata.md) (#282): the first-run
links ("First-run seeded links") come from the application's `defaultWorkspace.links`; the `defaultLinks`
prop is removed.
**Amended by** [ADR-0050](adr-0050-kept-link-context.md) (#314): cutting a panel's last source clears its
overlay unless the `resubscribe` rule declares `onUnlink: "keep"`; the kept values are persisted.
**Date**: 2026-09-06
**Amends**: [ADR-0016](adr-0016-panel-linking-fdc3-channels.md) — the **user-facing** linking model
only. Its context model, bus placement and emit/consume metadata stand unchanged; its FDC3 alignment
stands for intra-app linking, with one residual for the Phase-3 external bridge recorded under
Consequences.

## Context

ADR-0016 chose **user-joined colored channels** as the linking model and explicitly rejected the
alternative this ADR now adopts:

> **Explicit pairwise links (panel A → panel B).** Rejected as the primary model: fiddlier UX,
> harder to reason about at 20–40 panels (C2), and not the terminal idiom.

That rejection was made on UX grounds and on one architectural ground — FDC3 alignment, so the
Phase-3 OpenFin bridge stays a thin adapter. In use the UX judgement did not hold up. A colored
channel is an **indirection**: to answer "where does this chart get its symbol from?" the user must
read a dot on one panel, remember the color, and go looking for the other panels wearing it. What
they actually want to express is the concrete relation — *this chart follows that watchlist* — and
the channel forces them to encode it in a shared secret and decode it again on every glance. The
cost grows with exactly the panel count the rejection cited: at 20–40 panels, six colors are not
enough to keep unrelated relations apart, and reusing a color silently merges two groups that have
nothing to do with each other.

The architectural ground is answerable, and that is what makes this change cheap. **FDC3 has two
channel kinds**: User Channels (the colored ones) and **App Channels** — programmatic, named,
`getOrCreateChannel(id)`, with the same broadcast/retention semantics. "Panel A receives context
from panel B" is not a foreign concept that has to be reconciled with FDC3 later; it is an App
Channel named after B, which is precisely what App Channels are for. The Phase-3 bridge remains a
thin adapter, and the internal bus does not change shape.

## Decision

**Every panel implicitly owns one context channel; linking means subscribing to another panel's
channel.** The colored palette disappears from the user-facing model; the channel remains as the
implementation seam beneath it.

### Edge identity — a panel **instance id**, not a (window, panel) pair

The first draft of this ADR named an edge by `(windowKey, panelId)`. The design gate showed that to
be wrong twice over, and both failures point at the same missing concept:

- **Same id, two windows.** Panel ids are unique *within* a window (`panel-registry.ts` focuses an
  already-open id rather than opening a second instance) but repeat *across* them — the invariant
  `link-bus.ts` already keys members by `(windowId, panelId)` for. A channel named `panel:<P>` would
  merge the main window's `Prices` with the pop-out's `Prices`: link a chart to one and it silently
  follows both, and origin exclusion cannot help because they are genuinely different members.
- **Cross-window move.** `MoveCapture` carries the panel's framework state across a move
  (`window-move.ts`), and T4 in [features/panel-linking.md](../features/panel-linking.md) makes
  membership-survives-move an acceptance criterion. A `(windowKey, panelId)` edge names the panel's
  *old home*: after a move every inbound edge dangles, the pruning rule then deletes relations the
  user never touched, and reopening that id in the old window re-binds the survivors to a brand-new
  panel the user never linked.

So a panel carries a **stable instance id**, minted once and persisted in its own framework state:

```ts
interface PanelFramework {
  instanceId: string;                  // minted if absent when the panel becomes live; survives reload + move
  linkSources?: string[];              // instance ids, ordered by when they were added
  settings?: …;                        // unchanged
}
```

An instance id is **minted whenever a panel becomes live without one** (mint-if-absent), by the
window that owns it — never lazily, on first participation in a link. Lazy minting was an earlier
choice and it does not survive contact with the rest of the design:

- A panel that has never linked would have **no channel name to broadcast on**, so "emit is
  ungated" and "ids are lazy" cannot both be true. Every escape from that is worse: minting at first
  emit makes minting universal anyway for any panel with an `emits` rule, and keeping a gate puts
  the pure source — a watchlist nobody feeds — back in the silent-forever case this design exists
  to remove.
- The **keyboard path would be specified less than the pointer path** again. If the pick handshake
  is the minting moment, choosing the same panel from the candidate list has no id to name, and the
  accessible route needs its own invented exchange.
- Pruning needs to enumerate the instances a window holds. Eager minting means every open panel has
  framework state, so the set is exactly the values of `panelFramework`.

The cost is one persisted UUID per open panel. That is a real cost in a document that today carries
framework state only for panels with settings or a link, and it is worth paying: it converts three
different failure modes into one invariant — **an open panel always has exactly one instance id, and
that id is the panel's identity for as long as the panel exists.**

**The pick reply carries the source's id; it never mints one.** (The first rewrite said "freshly
minted", which read as re-mint-on-every-pick — orphaning every existing sink of a panel that is
already a source, since their edges name the old id.) With eager minting there is nothing to mint at
pick time, and both the pick and the list resolve a candidate to an id the owning window has already
published in its fragment.

### Instance-id lifecycle — the paths that actually mint, carry and lose one

"A move carries the id and rewrites nothing" is the claim the whole identity rests on, and it is
only true if every path that makes a panel live says which case it is in.

**The rule is mint-if-absent, keyed on `panelFramework[panelId].instanceId`, at every path that
makes a panel live** — not "mint at open". "Open" is not one path and does not cover the ones that
matter:

| path | what happens |
|---|---|
| catalog / `defaultViews` / an intent | no entry ⇒ **mint** |
| **restore** from a document fragment | entry carries an id ⇒ **adopt it**; otherwise mint — see below, because restore is the one path that cannot be driven off the entries |
| **adoption open** from a `MoveCapture` (the target adopting, or a boot adoption) | the capture carries the id ⇒ **apply it** |
| **timeout reopen** from the same held capture, at the source | **re-mint** the id, keep `linkSources` (below) |
| **reload** (`closePanel` + `openWith` on the same id, the O8 badge) | the entry survives the close ⇒ **adopt it**. An unconditional mint-at-open would re-mint on every reload and orphan every inbound edge |
| re-open of an already-open id | the registry focuses rather than opens, so nothing mints |
| a timeout or refusal reopening onto an id **already live here** | the capture is **discarded whole** — see below |

**Restore must enumerate panels, not framework entries.** `restoreFragment` iterates
`Object.entries(fragment.panelFramework)` and never enumerates the restored *panels* — and in every
document written before this change, a panel with neither a channel nor settings has **no entry at
all** (both guards drop it), which is most panels. So "mint if the entry has no id" would mint
nothing, and the invariant the design rests on — the set of instances is the values of
`panelFramework` — would be empty on the first restore of any existing workspace. The mint runs
**after `controller.restore(...)` succeeds and inside the same `try`**, over `controller.panels()`,
for every id whose entry lacks one; being inside the `try` means a layout that fails to restore
rolls the mints back with it. Restore also runs under the restoring guard, which makes
`scheduleSave` a no-op, so a restore that minted anything **flushes one save when the guard
clears** — otherwise the ids live only in memory and the next reload mints different ones.

**Both framework-state guards must carry the new fields, and there are two.** The ADR already names
`asPanelFramework`'s (`workspace-document.ts`). The second is in `restoreFragment`
(`app-shell.tsx`), and it is worse than a keep/drop guard: it **reconstructs** the entry from named
fields (`linkChannel`, `settings`) rather than passing it through, so an entry whose only content is
`instanceId` + `linkSources` is dropped on **every restore** — links would survive a save and
vanish on the next load, which is the failure that looks like "linking doesn't persist" and is
nowhere near the linking code. It is the same shape as the ADR-0028 bug its own comment records.

Those last two rows are the **same function**: `openFromCapture` is called from the two timeout
handlers, the boot adoption and the direct adopt, with the identical held capture. The rule cannot
be read off the capture, so it is a parameter — adoption applies the carried id, a timeout reopen
re-mints — and an implementer who reads only the table would otherwise find one row for two
behaviours.

`MoveCapture` is three named fields plus `panelSettings`, deliberately not the panel's whole
framework fragment (`window-move.ts`), so it gains `instanceId` **and** — from slice 3, when the
field exists — `linkSources`: a moved *sink* carrying only its id would arrive having lost every
source it followed, which is T4's own acceptance criterion. (Slice 1 lands `instanceId` alone.
`linkSources` is not merely inert before slice 3, it is unrepresentable: `PanelFramework` has no such
field, so a capture could only ever carry `undefined`. The cost is that both parse guards and the
capture parser are re-opened in slice 3 — noted here so it is a recorded deferral rather than a
rediscovered one, and slice 3's checklist carries all four sites.) Both are structurally validated by `parseMovePayload` like every other capture
field (it validates because the payload crossed a window boundary): `instanceId` a string,
`linkSources` an array of strings. A capture from a window running older code omits both, and the
target treats that as a fresh open — mint, no sources. **`linkChannel` stays in the capture until
the palette is removed** (slice 3): removing it in the slice that changes `MoveCapture` would drop
channel membership across a move while channels are still the live model, regressing T4 for two
slices.

**A capture never touches a panel this window already shows.** The window between sending a move and
learning its fate is a worker round trip, and the user can reopen the panel inside it — so a
reopen-on-failure can find the id already live, holding a freshly minted identity, its own view
state and its own panel-scope overrides. Restoring the capture over that would overwrite all three,
and the identity overwrite is the expensive one: every edge naming the new id would dangle. The
capture is therefore discarded **whole** rather than merged field by field — the same rule the
target applies when it already hosts the panel id, seen from the source's side.

Two failure paths in the move protocol destroy or duplicate identity and must be named:

1. **The move-timeout fallback reopens from the held capture** after `MOVE_TIMEOUT_MS` — while the
   target may have adopted the panel already and merely lost its ack (`sendToWindow` to an unknown
   target is a silent drop). Reopening with the captured id would put **two live panels on one
   `panel:<I>` channel**, the blocker this identity exists to prevent, re-created by the failure
   path. So a **timeout reopen re-mints the `instanceId` and keeps the capture's
   `linkSources`**: the panel comes back still following what it followed, and what it loses is its
   **followers** — which is unavoidable, since the ambiguity is precisely whether another copy of it
   is alive elsewhere. The user is already being told the move failed, and the alternative is
   silently merging two panels' context on one channel. (In the lost-ack case the id *is* alive in
   the target, so those followers keep following the moved copy rather than nothing.)
2. **The adopt path discards the capture when the target already hosts that panel id**, and acks
   anyway — today that loses viewState; under this ADR it also destroys the moved instance's
   identity and every edge naming it. The target must **refuse**, and refusal needs a wire
   representation: `MovePayload` is exactly three variants and `parseMovePayload` returns `null` for
   anything else, so "refuse" today means *not acking*, which falls into the timeout path above and
   therefore **re-mints** — losing precisely the edges the refusal was written to protect, ten
   seconds later. So the protocol gains a fourth variant, `panelRefused{adoptId}`.

   The source's handler is **the same five steps the ack and timeout handlers already use**, in
   order: clear the timer → **delete the pending entry** → `openFromCapture` with the carried
   `instanceId` and `linkSources` → `scheduleSave` → notify. Deleting the pending entry is not
   bookkeeping: a non-empty pending-moves map gates `publishFragment`, `saveWorkspace` **and**
   `scheduleSave`, so a handler that merely "clears its timer and reopens" leaves the window unable
   to save or publish for the rest of its session — the state-that-is-never-written shape this ADR
   names elsewhere. The timeout handler already deletes first, for exactly this reason.

   **Refusal and ack are mutually exclusive per `adoptId`.** Today's ack sits *outside* the
   already-processed guard, so the natural edit — adding a refusal inside it — sends both; if the ack
   wins the race the source commits the removal and the panel exists in **neither** window. A
   refusal naming an `adoptId` with no pending entry is ignored, mirroring the ack.

   **Two more non-acking early returns must refuse rather than fall silent**: the adopt handler
   returns without acking when it has no controller, and when a move is already pending in the
   target. In both the target *knows* it did not adopt, so the lost-ack ambiguity that justifies
   re-minting does not apply — they send `panelRefused` and the identity survives. This is inert in
   slice 1 (nothing reads ids yet) but the code lands here, and from slice 3 a rare cross-move race
   would otherwise orphan every follower.

   An older source that cannot parse the new variant drops it and degrades to the timeout, which is
   the documented worse-but-safe path. The reverse skew is worse and is **not** covered: a new source
   moving to an **older** target still meets discard-and-ack, which destroys the moved instance's
   identity silently. Given this repo's stale-bundle history that is worth stating out loud rather
   than discovering.

An inbound `instanceId` that collides with one the target already hosts is refused the same way —
(panel id already open, id already present) is one invariant seen from two sides. **The document
parse needs the same rule**: two entries in one fragment carrying the same `instanceId` would put
two live panels on one channel, which is the blocker this identity exists to prevent, arriving
through a file instead of a message. A structurally invalid new field behaves like a malformed
`linkChannel` does today — `parseMovePayload` returns `null` and the whole move fails to the
source's timeout — and an empty `linkSources` is normalized away, as `asPanelFramework` already does
for an empty settings map.

**Minting** reuses the house precedent (`mintSavedKey`), including its non-secure-context fallback,
rather than introducing a second id scheme. The mint site sits inside the open path, after its two
early returns (the builtin notifications panel, an unknown id) — both open nothing and must leave no
identity behind. It does not need to consult whether the registry opened or merely focused a panel:
mint-if-absent cannot mint for a live one, since every live panel already has an entry (`reconcile`
prunes only non-live ids, and restore mints for all live ones).

### The model

- **A panel's own channel.** Panel instance `I` broadcasts its user-initiated context on
  `panel:<I>` and on nothing else. It does not join its own channel and never receives its own
  broadcast. The channel name carries no window, so it is stable across reload and move.
- **Vocabulary**, because "inbound edge" was ambiguous enough to make two rules of this ADR
  contradict: a panel's **sources** are the edges it holds (its `linkSources` — what it receives
  from), and its **followers** are the edges *other* panels hold naming it. A panel loses its
  sources by its own state being dropped; it loses its followers when someone else's is.
- **A link is a directed edge, source → sink.** "Link this panel to that one" makes the panel
  holding the control the **sink**: it joins the clicked panel's channel and receives from it.
  Direction follows the user's sentence — *this chart follows that watchlist*.
- **Fan-in is a set.** A panel may hold several sources and may itself be the source for several
  panels: many-to-many, ordered by when each was added.
- **Mutual linking is two edges.** There is no separate bidirectional concept.
- **Cycles are inert by construction**, not by a guard: only a **user-initiated** selection emits,
  and a link-origin selection never re-broadcasts (`panel-selection.ts`), so a cycle propagates one
  hop per user action and stops.
- **Self-links are refused** at the control.
- **An edge whose source is not open is inert, not an error** — the normal state mid-restore.

### Ownership — only the owning window writes its own `panelFramework`

This is the constraint that shapes the rest, and it is not visible in the data model. Each window
publishes a **fragment** carrying its own `panelFramework`, and the saver builds the document by
taking every other window's map **straight from that window's latest fragment** (`app-shell.tsx`:
`own` + `mirrorRef.live()` + retained). A window that reached into a peer's map locally would have
its edit **silently overwritten** by that peer's next publish — no error, no conflict, just a link
that comes back.

Three consequences the rest of this ADR is built on:

1. **A window writes only its own map.** Any operation that must change another panel's state is a
   *request* to that panel's window, never a local write.
2. **A remote cut is the same three writes as a local one.** `link-membership.ts` shows a cut is
   `framework` **and** `linkBus.leave(...)` **and** `notify(...)`, and it is `notify` that reaches
   the coordinator's `onClear` and drops the standing overlay. A peer that only edits its map and
   republishes keeps its bus membership: the panel goes on receiving context from a source the user
   just unlinked, wearing an overlay it can no longer explain, until it is reloaded. This is the
   failure shape this codebase already knows — state that looks right in memory and is never
   written — so it is spelled out here rather than left to the implementer.
3. **A cut is cluster state, not a message to the current saver.** The precedent is the dismissed-
   window tombstone (`app-shell.tsx`): *the tombstone is cluster state — after a saver succession
   this window may not be the saver, so broadcast it and let every window record it*. An unlink
   that is merely handed to today's saver is lost on succession (routine — it happens whenever the
   saver window closes), and is also lost if the target window reopens from the not-yet-saved
   document before the save lands, or if a live peer closes before republishing.

So **unlink is expressed as a broadcast predicate, not as a set of writes**: *drop every edge naming
instance `I`*. Every window records it, and whoever holds matching state applies it — a live peer on
receipt (as the same three writes), a booting window during restore, the saver against retained
fragments at merge. It is idempotent, so a duplicate delivery needs no dedupe.

Idempotence is necessary and not sufficient: the predicate names an **instance**, not an edge, so a
predicate that outlives its purpose undoes work done after it. Cut `I`, re-link `chart → I` from
another window, let that window close, and a saver still holding the predicate deletes the edge the
user just created. The dismissed-window tombstone this is modelled on does not have that problem
because a window key is never re-created. So the predicate carries two things a property assertion
cannot supply:

- **It lives in memory, in every live window, and the saver's write is what covers everyone else** —
  with one gap the write cannot cover on its own. A window that boots INSIDE the save debounce loads
  a pre-cut document, seeds the edge and publishes as live, after which the retained-only replay can
  never reach it. So a window answers an `announce` with its outstanding cuts as well as its
  fragment: that is the one moment such a window is known to exist and be listening. Safe to
  re-broadcast because a cut is idempotent and TTL-bounded, and because the discharge is global — a
  re-linked instance is in no window's pending set, so nobody re-broadcasts a discharged cut.
  Like the dismissed-window tombstone it models, it is not persisted; unlike the tombstone, its
  effect must reach windows that were never running. It does not need to: an unlink schedules a save,
  so the cut is in the **document** before any later window can restore from it. The earlier claim
  that "a booting window applies it during restore" was wrong — a window that boots after the
  broadcast never saw it — and is replaced by the document being the carrier.
- **A stamp, and an ordering-aware discharge.** "Drop it when a fragment names `I` again" cannot
  tell a re-link from a *stale* fragment. **As built**, the discharge is not fragment-driven at all:
  re-linking BROADCASTS `swpLink: 'relink'`, and every window drops the predicate on receipt. That
  removes the stale-fragment ambiguity rather than resolving it — the replay only ever touches
  retained fragments, which belong to windows that are not running and therefore cannot hold a
  post-cut edge. The stamp survives for the other thing it bought: a relink still in flight when a
  cut is issued must not answer the newer cut, so both messages carry a clamped `at` and a discharge
  applies only to a cut at or before it.

  It must be a broadcast rather than a local delete: the cut is cluster state and the saver that
  replays it is usually a different window, so deleting it where the re-link happened leaves the
  predicate alive exactly where it does damage.

  **Known residual**: the discharge is per-INSTANCE, not per-EDGE. Re-link anything to `S` before the
  first merge after cutting `S`, and retained followers of `S` that were never re-linked keep their
  edge. The window is one save debounce wide, and the alternative — tracking every cut edge
  individually across windows — is a great deal of machinery for a case the user cannot perceive.

- **A TTL, not a session bound.** "It does not outlive the issuing window's session" is
  unobservable for exactly the reason pick mode holds a lease: a **killed** window sends nothing and
  the registry reports only graceful closes, so a predicate bound to the issuer's session lives
  forever in every peer. It expires on a TTL instead — generous against the save debounce, since the
  save it triggers is what makes it durable, and short enough that a stale predicate cannot outlive
  a working session. "Expire once a document is written without the edge" is exact but has no owner:
  only the saver writes documents, and a non-saver has no way to learn the document is clean.

The predicate is also a cross-window message whose effect is *deleting user links*, so it is
scope-checked and structurally validated like every other one (`parseRegistryPayload`'s shape), not
trusted as an object.

**Who audits it.** The initiator cannot: it sees its own map and live peers' `panelFramework`
through the mirror, but retained (offline) fragments live only in a document-loading window's
parse — which a scratch or adopted secondary never has. So **whoever applies an edge records
`panel.unlink`**, attributed to the initiator carried in the predicate. Every edge is held by
exactly one window (a live sink, or a retained fragment the saver rewrites), so that is exactly-once
*and* covers the offline case, and the double-counting worry that argued for initiator-side auditing
does not arise.

### Persistence and pruning

- **Legacy `linkChannel` is dropped on parse**, not migrated. Converting a channel of *n* members
  into the faithful mesh of *n(n−1)* directed edges produces a workspace no user would recognize as
  theirs. Panels come back unlinked and the user re-expresses the two or three relations they rely
  on. This is a one-way migration and the ADR says so out loud.
- **`asPanelFramework` must keep an entry that has only `instanceId`/`linkSources`.** Its guard
  today keeps an entry only `if (kept.linkChannel !== undefined || kept.settings !== undefined)`;
  adding fields without extending it drops every link-only panel's state on **every reload**. This
  is the same bug the file's own comment records ADR-0028 fixing for settings-only panels, and it is
  called out here because it is a one-line omission that reads as unrelated.
- **Pruning is the saver's, at merge time, against the union it is already assembling.** The first
  rewrite said "each window prunes its own map", which is not computable in the windows that most
  need it: the retained set comes from `lastParsedRef`, which is populated only by a document load —
  main-window boot, a `#swpRestoreKey` secondary, saver accession, or this window's own save. An
  **adopted** window and a **scratch secondary** never load one, so their retained set is empty and
  the rule would delete every edge whose source lives in a saved-but-not-live window, contradicting
  the lifetime rule below. The saver, by contrast, holds the whole union **by construction** — the
  merge is literally `own` + `mirror.live()` + `retained` — so it prunes the document it writes and
  nothing else. A live peer that republishes an unpruned map is not an oscillation: the peer's dead
  edge does nothing, the next merge prunes it again, and the peer receives the pruned version on its
  next load. Live windows never prune.

- **Pruning is gated by a condition that exists — and the gate is not optional.** Implementing this
  without one deleted real links: the first merge after a fresh boot runs before the main window's
  own panels have been restored, so every edge pointing at them looked orphaned for exactly one
  merge. Reopening a saved window came back with its links gone.

- **The gate, concretely.** "Not before the mirror has settled" is not a
  signal: `announce` is fire-and-forget, `WindowMirror` has no peer count, no timestamps and no
  completion event, and a merge is scheduled by every arriving fragment. For a rule whose effect is
  deleting user relations, the gate is operational instead: an instance is pruned only when it is
  absent from the union across **two consecutive merges separated by more than the publish
  debounce**, never within a settling window of accession or announce, and never while a move is
  pending for that panel. Absence-pruning is the conservative backstop; the primary path is the
  event — the close-destroy signal already says an instance is gone, and nothing needs inferring
  from silence.

- **A link therefore lives exactly as long as both endpoints live in the saved workspace.** Closing
  a source window does not break it; closing the *panel* does.

### The controls

Both are **framework actions** at global scope, the shape #119 established for
`chrome.move-to-window` (a global action opting into `panel-header` inherits into every header, and
pins once for all panels rather than once per panel id):

| action | placement | control | why |
|---|---|---|---|
| `chrome.link-panel` | `toolbars: { 'panel-header': 'pinned' }` | **button** | Press it, then click the panel to follow. Pinned, because a control reached for mid-analysis should not be a menu deep — and it stays unpinnable like any other pin. |
| `chrome.link-panel-from-list` | `toolbars: { 'panel-header': 'available' }` | dropdown | The same edge, chosen **by name**. In the overflow menu (#173). |
| `chrome.unlink-panel` | `toolbars: { 'panel-header': 'available' }` | button | Unpinned by default: in the header's overflow menu, promotable by anyone who wants it. |

All three declare `menuLocation` (load-bearing since 1.9: `buildMenu` omits a member with no menu
path, so a pinnable-but-menuless action is unreachable when unpinned — and since #173 that is what
keeps the by-name list, the keyboard route, reachable) and `visibleWhen: panel.id` (a
global action is visible to every global surface including the menu bar, where "link this panel" has
no subject).

**On "the settings menu".** The request placed unlink-all "in the settings menu (i.e. unpinned by
default)". It goes in the **panel header's overflow menu**, not the settings gear: per ADR-0029 the
gear *"stays a sibling of that menu, not an item in it"* and hosts settings **declarations**, not
actions — there is no way to spell "unlink this panel" as a setting. The overflow menu is the
surface that satisfies what the request actually asks for (present, not pinned), and the
substitution is recorded here rather than made silently.

**`chrome.link-panel` starts the pick; the list is a sibling action.** Pressing the pinned button
puts the window into pick mode directly. The candidate list — every open panel across all windows
except this one and its existing sources — is `chrome.link-panel-from-list`, in the overflow menu.

> **Correction (#173, on user feedback).** This originally read *"`chrome.link-panel` opens a list,
> and the list offers the pick"*, with **"Pick on screen…"** as a final entry. That inverted the
> feature: the gesture it exists for — *press it and then click the panel to link to* — cost three
> clicks behind the secondary route, and a dropdown spends header width a button does not. The two
> swapped places.
>
> The original justification stands and is what makes the swap safe rather than a regression: *a
> click-to-pick-only control is unreachable by keyboard and invisible to a screen reader, and this
> project has already shipped that mistake once (#119's submenu that no arrow key could reach).* So
> the list does not go away — it moves to the overflow menu and remains **the keyboard route**, and
> the only route to a panel that is not on screen (a background tab in another group, a minimised
> window), which a pointer gesture cannot reach at all. Its reachability is now load-bearing rather
> than incidental, and #173 found it was in fact broken: the framework list resolver matched the
> surface container exactly, while the overflow menu nests it as `panel-header:menu`, so that copy
> of the list had been rendering **empty** since it existed. Every test drove the pinned copy.

Two things the list must get right that the window picker did not have to:

- **A panel title is not a discriminator.** `moveTargetOptions` names a *window* by the set of
  panels in it, which is discriminating; a panel is named by its own title, which is not — the same
  catalog panel open in three windows yields three identical `Prices` rows. A candidate is labelled
  **panel title + window disambiguator**. The window naming is reusable but not directly: it is fed
  the mirror, which holds *other* windows only, and a window containing `Prices` is itself named
  partly "Prices", which disambiguates the cited collision poorly. So candidates in the **requesting
  window** — the common, intra-window case — carry **no** window suffix (they are simply "here"), and
  remote ones carry the window's name with the candidate's own title elided from it — and where that
  elision empties the name (a window holding only that candidate), the row falls back to the
  window's position rather than reading "Prices — Empty window". A panel whose
  title the app no longer declares is named by its window and its role, never by its raw id.
- **An inert candidate is worse than an absent one.** A candidate that emits nothing is a
  guaranteed-silent source (ADR-0016: "an unmapped view simply doesn't link"), so it is listed
  **disabled with the reason** rather than dropped — dropping it makes a panel the user can see
  unaccountably absent. Capability is the **union over the panel's views** (`emits`/`consumes` are
  per view, candidates are panels), and a candidate that emits only types this sink does not consume
  is disabled the same way. The **sink**'s own capability is a property of the control, not of the
  rows: a panel that consumes nothing says so once, on the control, instead of rendering a list in
  which every row is disabled.

### First-run seeded links (#92) are replaced, not dropped

`AppShellProps.defaultLinkChannels`, its first-run seeding, the deliberately audit-free
`HostLinkMembership.seed` (a seeded default is not a user action, so it must not record a
`panel.link`), and the demo app's `DEFAULT_LINK_CHANNELS_BY_APP` are all channel-shaped. Under this
ADR they would simply stop working and a showcase app would boot unlinked — a shipped behaviour
disappearing without a decision.

> **Amended by [ADR-0049](adr-0049-first-run-and-event-log-from-metadata.md) (#282).** The
> `defaultLinks` prop below is REMOVED. The same shape is declared by the application's metadata as
> `defaultWorkspace.links` (1.24), seeded the same way. The paragraph below still describes the
> mechanism; read its `defaultLinks` prop as `defaultWorkspace.links`.

It is **replaced**: `defaultLinks?: Record<sinkPanelId, sourcePanelId[]>`, seeded on first run in the
window that opens the default views, resolved to instance ids at seed time (eager minting is what
makes this expressible — the ids exist the moment the panels open) and applied through the same
audit-free `seed` path. An entry naming a panel the app does not declare is dropped, like any other
unresolvable default.

### Pick mode — the cross-window protocol this repo has already solved once

The cross-window tab drag (#102–#104) is the same problem: a transient, viewport-covering, modal
overlay coordinated across windows over a fire-and-forget broadcast. Pick mode adopts its protocol
rather than re-deriving a weaker one:

- **A `pickId` nonce** on every message. The drag has `overlayDecision` precisely so a stale start
  cannot retarget a newer one; without it a late `pick.done` creates an edge for a pick already
  cancelled.
- **A lease, not an event.** Overlays are held by a heartbeat with a TTL (the drag uses 5s/15s), not
  released by a single cleanup message. `Escape`, a pick and a graceful close are the happy paths;
  a **killed** requester window sends none of them, and the registry reports only *graceful* closes,
  so without a lease every other window is left wearing a click-eating overlay with no owner. The
  heartbeat is also what lets a window **opened mid-pick** join the mode.
- **Identity comes from the host stamp, never the payload.** `windowBroadcast` delivers a
  host-stamped `fromWindowId`; the drag's rule is that window identity comes only from it. So
  `link.pick.start` carries a `pickId` and the requesting *panel*, and the requesting *window* is
  whatever the host stamped.
- **The reply is targeted and acknowledged.** `sendToWindow` to an unknown target is a silent drop
  whose only failure signal is the caller's timeout, so the pick reply — which carries the source's
  existing instance id, never a newly minted one — is answered, and a timeout surfaces "couldn't link" rather than
  leaving nothing. The acknowledgement is a **fourth message**, `ack{outcome, reason?}`, sent back
  to the window that clicked. It is not ceremony: the window whose user is waiting cannot evaluate
  most of the refusals itself. "This panel emits nothing" is checkable where the click happened, but
  *self-link*, *already a source*, and *the requesting panel is gone* are facts only the requester
  holds — and `panelLinks.link` no-ops silently on the first two. Without the ack, a pick that
  refuses looks exactly like a pick that worked, which is the "silently doesn't link" failure the
  candidate list's disabled-with-reason rule exists to prevent, reintroduced on the other surface.
- **The requesting window enters pick mode locally.** `windowBroadcast` **excludes the sender**, and
  the common case is linking two panels *in the same window*: an implementer who wires only the
  broadcast path ships a picker that works across windows and does nothing in the one you are
  looking at.

Termination paths, all of which must actually end it: the pick; `Escape` in **any** window —
**document-level and joining the claim stack** (`pushEscapeLayer`), never bound to the overlay:
making covered content `inert` drops focus to `document.body`, so an overlay-bound listener would
fire only in whichever window happens to hold focus. Registering a layer is not enough on its own —
the stack is passive, and something has to consult it from a real key event; consulting it is what
yields Escape to anything opened INSIDE the pick, since layers pop innermost-last; an
explicit **Cancel** affordance; the requester window dying (lease expiry — the **backstop**, correct
for a kill but too slow for an ordinary close, so a graceful close is handled eagerly off the
registry's host-stamped `windowClosed`, exactly as the drag does); the requesting **panel** closing
or moving while its window lives — keyed on the panel's **instance id**, not its id, since a
close-and-reopen would otherwise look like the panel never left; and a **second pick superseding
this one** — the drag's overlay slot is latest-wins, so a superseded requester must end locally
rather than sit behind another window's overlay, still heart-beating and still willing to accept a
`picked`. For that to fire at all, the requester's own overlay must occupy the **same single slot**
as a remote one, stamped with its own window id; a separate local overlay would render twice and
never be superseded.

Note that "press the link button again" is *not* a termination path. Since #173 it genuinely is a
button, so the reason is no longer "its press merely opens a list" — it is that during a pick the
whole panel header is under the overlay and `inert`, in every window including the one that started
the pick, so the button cannot be pressed at all. That was always the load-bearing half.

> **Correction (design gate, before slice 5).** An earlier draft ended that paragraph "while a pick
> is active the trigger renders as **Cancel pick**, which is the affordance that actually exists."
> It does not exist and cannot be built, for three independent reasons: the trigger lives in a panel
> header, which is *inside* the panel's own `data-sc-panel` container and therefore under the
> overlay and `inert` — in the requesting window too, since that window enters pick mode locally;
> `chrome.link-panel` is one static global `ActionModel` inherited into every header, so relabelling
> it relabels all of them and there is no per-surface label state to relabel just one; and headers
> repaint off `toolbarRerendersRef`, which has no pick-state subscription. **Cancel is a control
> inside the overlay**, in every window — which is what the "explicit Cancel affordance" path above
> already promised. During a pick the overlay is the only interactive surface there is, so it is the
> only place a cancel control can live. For the same reason there is no "Cancel" entry in the list.

**Refusals reach the user who clicked.** The list disables a candidate that cannot help and says
why; the overlay has no disabled state, so the equivalent is split by where the fact lives. "Emits
nothing" is evaluated **in the clicking window**, which refuses on the spot with the reason and no
round trip. Everything else — self-link, already-followed, the requesting panel gone — travels back
in the `ack`. Sending regardless and letting the requester quietly no-op is the one option
explicitly rejected: that is the failure this rule exists to prevent.

**Accessibility.** The overlay is a labelled `role="region"` with a non-color cue, mirroring the
drag overlay — **not** `aria-hidden`. An `aria-hidden` full-viewport layer over focusable content is
an `aria-hidden-focus` violation, and it would leave a screen-reader user in a window they did not
put into pick mode with a window that has silently stopped responding to the mouse and no
announcement. Entering pick mode is announced in each window. The keyboard path is the list action
in the panel header's overflow menu (`chrome.link-panel-from-list`, #173) — reachable by Tab to the
overflow trigger, then arrow keys, since `buildMenu` renders it as an arrow-reachable submenu
(#119). But that list is in the *requesting* window, so it cannot be the answer for the others.

`inert` needs its nodes named, because the obvious reading disables the Cancel button it is supposed
to protect: `inert` is inherited by the whole subtree and **cannot be un-set on a descendant**, and
the drag overlay this one mirrors is a *child* of `.sc-app-shell`. So the pick overlay is rendered
as a **sibling** of the shell root, and `inert` goes on the shell root alone — one node, covering
the topbar, the dock and every panel, with the overlay outside it. Surfaces that portal to
`document.body` are outside both: the row action menu is dismissed on pick start, and the choice
popup that started the pick closes on select. A modal dialog or a toast open at pick start stays
interactive — a recorded residual, not a claim.

Role follows where focus goes, which differs by window. In the **requesting** window focus moves
into the overlay, so it is a `role="dialog" aria-modal="true"` with a label and the focus-containment
contract that implies. In **other** windows focus is deliberately *not* moved — putting a user
somewhere they never asked to be, in a window they did not act in, is its own harm — so the overlay
is a labelled `role="region"` and the announcement rides a polite live region that is **already
mounted** when the text arrives (a region inserted with its content already present is generally not
announced), and only in those windows: the requesting one hears it from the dialog it is focused
into. An `aria-modal` that never receives focus would be a lie; a region that is the only non-inert
thing in the document is honest.

Focus is **captured and restored in every window**, not only the requesting one. Declining to move
focus does not preserve it: `inert` blurs the focused element to `document.body` a frame later
wherever the overlay goes up. So not focusing the other windows is about not putting their users
somewhere new; the restore is what gives them back where they were.

### Unlink-all

`chrome.unlink-panel` cuts every edge touching the panel — the sources feeding it **and** the edges
other panels hold onto it — so that "unlink" leaves the panel inert rather than still driving three
others. It is issued as the broadcast predicate above (*drop every edge naming instance `I`*, plus a
local clear of `I`'s own sources), which is what makes it survive saver succession, a peer closing
before it republishes, and a window that reopens before the next save.

Each cut edge is audited separately rather than as one summary, so the trail answers *which*
relation was removed (bounding the events at roughly twice the panel count **per unlink-all**, not
per session). **Whoever applies an edge records it**, attributed to the initiator carried in the
predicate — see §Ownership: the initiator cannot enumerate edges held by offline windows, so
initiator-side auditing would silently omit exactly the cuts nobody else is watching.

### What changes in the bus, and what does not

**Unchanged**: per-type retention, replay-on-join, `(windowId, panelId)` member keying, origin
exclusion, de-dupe, member reap on window close, and the leader-fallback bridge.

> **Amended by [ADR-0032](adr-0032-panel-events.md).** Retention, replay-on-join and de-dupe stay
> unchanged for every context type this ADR is about — they are how context-as-STATE behaves. They
> do not hold for a **panel event**, which is delivered on a non-retained, non-de-duped class of the
> same bus. That ADR also closes a leak this list did not notice: `broadcast` `ensure()`s a channel
> and the idle-drop needs both members and retained context empty, so the `destroy` signal planned
> in slice 3 below was never implemented and channels are never reclaimed. **No SWP frame and
no metadata change**: the per-view `linking` block (`emits[]`/`consumes[]`) and `contextTypes[]`
describe what a view *says and hears*, independently of who it is wired to.

**Changed** — and each of these is a place where "the bus keeps its shape" would mislead an
implementer into a half-migration that works until it doesn't:

- **Membership becomes a set.** `join` currently *leaves the prior channel first*, and
  `memberChannel` is a `Map<memberKey, ChannelId>`. Fan-in makes both multi-valued; `leave` becomes
  per-channel and `removeByKey` must drop every membership of the key.
- **The emitter's channel has to cross the window→worker boundary, and today nothing carries it.**
  The worker receives `{type:'linkBroadcast'; panelId; context; cause}` and resolves the channel from
  `memberChannel` — the panel's *inbound* set — and `ChannelState` has no owner field at all. So
  "`broadcast` addresses `panel:<I>` and creates it" and "reap a channel whose owning port is gone"
  are both unimplementable until the instance id reaches the worker. Either `linkBroadcast` carries
  the emitter's channel (and `linkLeave` gains one, since leave is now per-channel), or the window
  registers ownership explicitly — and whichever it is must ride the leader-fallback re-attach
  replay alongside the joins, or a takeover leaves the worker not knowing who owns what. This is the
  mirror image of the `onContext` seam below, and the more consequential of the two.
- **The window-side proxy is multi-valued too.** `client.ts`'s `linkChannelOf` is a
  `Map<panelId, ChannelId>` and drives *two* things: the incoming dispatch filter, and the
  **leader-fallback re-attach replay** that re-sends every `linkJoin` after a host takeover. An
  implementer who makes the worker additive and leaves the proxy alone ships links that work until a
  takeover, at which point every panel silently re-joins one arbitrary source and drops the rest.
  This is on the change list, not the untouched list, and the fallback test must use **two** sources.
- **Emit stops being gated on membership.** The coordinator returns early when the panel's channel
  is `CHANNEL_NONE` — i.e. when it has no membership. Under this ADR a panel's membership is its
  *inbound* sources, so the canonical source (a watchlist nobody feeds) has none and would broadcast
  **nothing, forever**. The gate is removed and emit becomes unconditional: a panel always owns its own channel, so the
  "don't chatter when unlinked" rationale no longer applies.
- **`broadcast` creates the channel** (landed in slice 2, with the seam: once the emitter names its
  own channel, creating it is the only coherent behaviour, and deferring it would have shipped a seam
  whose obvious use was still broken). It used to resolve the channel from the *broadcaster's own
  membership* and return if absent, so a source with no sinks yet retained nothing — and the headline benefit (linking to a watchlist immediately delivers its current
  selection, because the retained context replays on join) would not happen for the **first** link,
  which is the one the user is watching.
- **A channel now has a lifetime, and three different events must not be confused for it.** The
  idle-drop requires `members.size === 0 && contextByType.size === 0`, unreachable once a channel has
  carried anything: with a fixed six-colour palette that was a bounded leak; one channel per panel
  instance over a worker that outlives every window is not — and a sink linking to a panel closed
  hours ago would be replayed a context from the previous incarnation. The bus gains a destroy
  signal, and the three events that look alike must be told apart:
  - **The user closed the panel** → destroy `panel:<I>`. The instance is gone for good; sinks naming
    it hold dead edges, pruned at the next merge.
  - **The panel left this window** (a move) → **do not destroy**. `reconcile` fires as soon as the
    panel leaves the live set, and destroying here would silently drop every surviving sink *in other
    windows* from the bus while their `linkSources` still names `I` — a source panel's followers
    would go quiet until reload, which is precisely the case this design spent a section on.
    `pendingMovesRef` distinguishes the two, but the test must be "is **this panel** in a pending
    capture" — every existing read of it is a `.size > 0` check, and a panel genuinely closed while
    an unrelated move is in flight would be misread as moved and never destroy its channel. The
    reconcile coalescing added for #58 exists to tolerate exactly this churn.
  - **The window went away** → members are reaped by port closure, but a **killed** window sends no
    destroy at all. So the bus also drops a channel whose owning port is gone and which has no
    members, independent of retention. Correctness must not depend on a message a crashed window
    cannot send — the same reason pick mode holds a lease rather than trusting a cleanup event.

### Resolving an instance to a NAME needs the registry, and the registry needs asking

An edge names an instance; a header badge and a candidate list need a title. The map from one to the
other is the live window registry — the source may be in another window — which makes two things
load-bearing that neither the data model nor the bus implies:

- **Anything displaying a link must redraw when the MIRROR changes**, not only when the edges do. A
  panel whose source lives elsewhere renders before that window's fragment arrives, so a badge
  subscribed only to its own edges draws blank and never corrects itself.
- **A window that joins late must ASK.** Publishing is one-way: a restored secondary that only
  publishes its own fragment never learns about its peers until one of them happens to change. The
  main window already announces when it warms its mirror; every window needs to, or a restored panel
  that demonstrably still follows its source shows no sign of doing so.

Both were found by running it — the link worked and the badge was empty, which is the failure mode
that looks like the feature is broken while the feature is fine.

### Metrics — a new name, and the old special case deleted

`client.link.members` carries a `{channel}` tag the server allow-lists against the fixed palette,
bucketing anything else to `other` (#78, a label-cardinality defence). Three things are wrong with
carrying it forward, and only the first is the one the first draft caught:

1. Channel ids become `panel:<instanceId>` — unbounded and user-influenced, so every sample would
   bucket to `other`.
2. **Dropping the tag client-side is not sufficient**: `AuditGateway.summaryFor` applies the
   dimension to *every* `client.link.members` sample and maps an **absent** tag to `other` too. The
   result is precisely what this section exists to avoid — a metric that keeps reporting under a
   dimension that has stopped dimensioning anything.
3. The **measurement itself moves**. Today the bus reports each channel's member count — fan-*out*.
   What is now meaningful is sources per panel — fan-*in*. Same name, different quantity, one time
   series meaning two things across a deploy.

So: a **new metric `client.link.sources`** (dimensionless distribution), added to the server's
`CLIENT_CATALOG` and to doc 10, and the `METRIC_LINK_MEMBERS` special case plus `LINK_CHANNELS`
**deleted**. Keeping the allow-list as "defence in depth" once no legitimate client produces the tag
would only launder a forged sample into a real palette bucket, which is worse than rejecting it.

**Rollout is server-first.** `CLIENT_CATALOG` drops-and-counts any name it does not know, so a client
emitting `client.link.sources` against an older server loses every sample silently — the failure this
whole section is about, one deploy earlier. The old entry leaves the catalog in the same change;
deleting the `summaryFor` special case and `LINK_CHANNELS` does not by itself remove it.

**`client.link.broadcasts` changes meaning too**, and for the same reason the members metric does:
with the emit gate gone it counts user selections in every emitting panel rather than broadcasts by
*linked* panels — a meaning and a volume change across one deploy. It keeps its name (the quantity is
still "contexts this client put on the bus"), and the change is noted in doc 10 so a step in the
series is not read as a regression.

Audit ids `panel.link` / `panel.unlink` are already allow-listed and keep their names; their detail
carries the source instance instead of a channel.

### Fan-in: one computed overlay, never cleared-then-refilled

Two sources may emit the same context type. The rule is **most recent arrival wins, per type** — the
same thing two members of one channel do today.

Making that true requires more than it sounds, because the sink's overlay holds **one** clause set
and each context *replaces* the prior one, so "per type" is already approximate for two types and
fan-in multiplies it by N sources. The sink therefore keeps its own **last value per (type, source)**
and computes the overlay from it as a single state:

Two seams have to change for the sink to be able to key anything by source, and neither is visible
from the ADR's change list unless it is said here:

- **The source identity is thrown away at the window boundary.** `client.ts` filters incoming
  context by channel and then calls `cb(context, cause)` — the channel, which is the source, is on
  the wire and never reaches the listener. `onContext` must carry it.
- **Clear-on-unlink is the wrong shape.** The coordinator clears on any membership change, driven by
  a `subscribe` callback that says only *which panel* changed. It becomes "sources changed →
  recompute", which is a signature change to the membership notification, not a new call site.

**The selection function, written out** because it is the one thing an implementer must not guess:
the table is kept **per view** (the clause mapping is per view, not per panel — a panel's views
consume different types), keyed `(type, source)` and holding the last context for each; for each
type the **most recently arrived** surviving entry wins outright; the overlay is the union over
types of the winning entries' clauses, computed as one value and assigned.

Note this **changes single-source behaviour too**, and deliberately: today each context *replaces*
the overlay, so a view consuming two types keeps only the last to arrive. Union is what makes fan-in
coherent, but it introduces two states that replacement could not reach — two consume rules mapping
different types onto the same column, and two contradictory `eq` clauses producing an empty grid.
Both are metadata the app author wrote; the rule is last-arrival-per-type wins, and a rule pair that
targets one column is a publish-time coherence question, not a runtime one.

- **Unlinking one source recomputes and replaces** the overlay from the remaining sources' values.
  The obvious implementation — clear, then re-join to trigger the bus's replay — is wrong twice: the
  replay arrives in **source add order**, not recency, so the panel can flip to an older source's
  stale context than the one it was showing; and between the clear and the async worker round-trip
  the overlay is empty, so a `resubscribe` chart re-subscribes **unfiltered** (a full-history fetch)
  and then re-filters.

## Alternatives considered

- **Keep channels and add direct links alongside.** Rejected: two linking models in one header is
  worse than either, and every "why is this panel following that one?" would need both answers
  checked. The request is a replacement.
- **A pairwise link registry that does not reuse the channel bus.** Rejected: it would re-implement
  per-type retention, cross-window fan-out, origin exclusion, member reaping and leader-fallback
  parity — which exist, are tested, and are the hard parts — to avoid a naming convention.
- **Mutual (undirected) links.** Rejected as the primitive: it cannot express "the chart follows the
  watchlist but the watchlist ignores the chart", the common case, and a user who wants mutual can
  say it twice. Directed also removes ping-pong structurally rather than by suppression.
- **One source per panel.** Rejected: it makes "unlink all" meaningless and cannot express a blotter
  following both a watchlist and a chart.
- **`(windowKey, panelId)` as the edge reference.** This was the first draft's choice and the design
  gate rejected it: it merges same-id panels across windows into one channel, and a cross-window
  move leaves every inbound edge naming the panel's old home — after which pruning deletes relations
  the user never touched and a reopened id re-binds the survivors to a panel they never linked. A
  rewrite-on-move protocol would fix the second half at the cost of a third cross-window write path.
  An instance id removes both failures instead of handling them.
- **Bare panel ids.** Wrong, not merely limiting: they repeat across windows.
- **Migrating existing channel memberships into an equivalent mesh.** Faithful in theory,
  unrecognizable in practice.
- **Minting an instance id lazily, on first participation in a link.** This was the first rewrite's
  choice, to keep framework state off panels that never link. The design gate showed it is not
  compatible with the rest: a panel with no id has no channel to broadcast on, so "emit is ungated"
  and "minting is lazy" cannot both hold, and the candidate list has nothing to name a
  never-linked panel by — which would have left the accessible path specified less than the pointer
  path for the second time in one document. Eager minting costs one UUID per open panel and buys a
  single invariant in place of three special cases.

## Consequences

**Positive**: the relation a user wants to express is the relation they draw, and it reads back off
the panel that holds it ("follows: Prices — pop-out") instead of off a colour shared with panels
elsewhere; unrelated pairs cannot collide the way two groups reusing one colour do; direction is
expressible; retention makes a new link sync instantly; loop safety improves structurally (a panel
cannot broadcast into a channel it listens to); no protocol change, no metadata change, and the bus
core keeps its shape apart from the enumerated set-valued changes.

**Negative**:

- An edge is stored on the sink and names the source, so **every operation on the other end is a
  request, not a write** — a constraint that did not exist while membership was one panel's own
  channel, and the reason unlink is a broadcast predicate rather than a loop over writes.
- Pick mode is a **modal cross-window mode with six termination paths**, each of which must
  genuinely end it; it inherits the drag's lease machinery because a killed window sends nothing.
- A **panel instance id** is a new persisted identity on **every** open panel, so every workspace
  document grows framework state it did not have. It must survive move, restore and the
  framework-state parse guard, and every path that opens a panel has to declare whether it is
  minting a new identity or applying a carried one.
- Colored channel membership in existing saved workspaces is **lost** (one-way migration).
- The at-a-glance cue must be rebuilt **without colour as its identity** — a tab dot that encoded a
  channel becomes a link indicator that must name what it points at.
- **The FDC3 argument holds for the internal seam and not for all of Phase 3.** An App Channel is a
  fair model for `panel:<instance>`, the bus does not change shape, and ADR-0016's own rejection of
  multi-channel-per-panel already anticipated App Channels for programmatic wiring. But Phase 3 is
  scoped as *external* FDC3/OpenFin linking, and external apps join **User** Channels — the coloured
  ones. Retiring the palette as a user concept removes the only affordance a user has for putting a
  panel on the channel a third-party app is on, and App Channels require both sides to agree a name
  out of band, which a user cannot do from this UI. Phase 3 will therefore need a separate "join
  system channel" control. That is a real residual cost, recorded here rather than argued away.
- ~~**The candidate list disables on `emits`, not on type intersection.**~~ **Discharged by
  [ADR-0032](adr-0032-panel-events.md) §4** (#176 slice 3): capability is now the intersection of the
  source's emitted types with the sink's consumed types, at both the list and the pick. The stated
  reason for the deferral — that the narrower rule "needs each side's `linking` block resolved
  through the window registry, which the mirror does not carry" — was **false**, and the code already
  showed it: the list builds its windows from mirror fragments (panel **ids**) and resolves both title
  and capability from the **local** app model, which is identical in every window. The mirror never
  needed to carry a `linking` block.
- **The panel-header overflow popup is body-portalled**, so it is outside both the shell root and
  the overlay. It closes itself when an action is invoked, so starting a pick from the menu leaves
  nothing interactive behind — but it is outside `inert` by construction, not by argument.
- **A window opened in the gap before the next heartbeat is not yet inert** and can start a
  superseding pick. Pre-existing, and one click cheaper since #173.
- **The sink's own capability is still unchecked.** This document asks for "a panel that consumes
  nothing says so once, on the control"; nothing implements it, and a one-press pick is where it
  bites hardest — the user enters a modal mode, clicks, is told the link was made, and nothing ever
  happens. `visibleWhen`/`enabledWhen` are expr guards over the invocation context and cannot see a
  view's `linking` block, so a framework-computed disabled reason for a **button** has no seam yet.
  Recorded rather than built (#174).
- **The overlay does not show which panels are pickable.** The list disabled an unusable candidate
  with its reason *before* the user committed; the pick tells them only afterwards. The overlay
  already measures every candidate's rect, so outlining them is cheap — recorded, not built (#174).
- **`inert` does not reach outside the shell root.** A modal dialog or a toast open when a pick
  starts stays interactive during the pick. The row action menu is dismissed on pick start and the
  choice popup that started the pick closes on select, so the reachable cases are narrow, but they
  are not empty.

**Follow-up obligations**

*Docs to update* (the gate found the first draft's list incomplete):

- [ADR-0016](adr-0016-panel-linking-fdc3-channels.md) — status note (`Accepted (amended by
  ADR-0031)`) and strike the two now-reversed bullets: the rejection of pairwise links, and the
  user-facing rejection of multi-channel-per-panel. A reader landing there from
  `07-metadata-schema.md` is currently told the opposite of what the system does.
- [features/panel-linking.md](../features/panel-linking.md) — rewrite around edges; T4
  (membership survives a cross-window move) now reads on `linkSources` + the instance id.
- [components/frontend/panel-linking.md](../components/frontend/panel-linking.md) — the user-facing
  half, the "app-scope channel palette" line, and the metric paragraph.
- [components/frontend/layout-manager.md](../components/frontend/layout-manager.md) — the #120
  link-dot contract → the header control plus a **non-colour** tab indicator; the move capture; and
  the worked JSON example, which still shows `"linkChannel": "red"`.
- [system/07-metadata-schema.md](../system/07-metadata-schema.md) — only the sentence naming
  `framework.linkChannel` (verified: there is no palette in the schema, so "no metadata change"
  holds).
- [system/10-observability-and-audit.md](../system/10-observability-and-audit.md) — replace the
  `client.link.members{channel}` row with `client.link.sources`, and note the meaning change in
  `client.link.broadcasts`. `protocol/swp/soliscode/swp/v1/telemetry.proto` uses
  `{"channel": "red"} for client.link.members` as its worked example for the tags field (a comment,
  no wire impact) — update it with them.
- [system/05-frontend-architecture.md](../system/05-frontend-architecture.md),
  [features/layout-and-windowing.md](../features/layout-and-windowing.md) (the "link-group control"
  in the tab anatomy), [modules/client-packages.md](../modules/client-packages.md),
  [features/workspaces.md](../features/workspaces.md) (`linkSources`, `instanceId`).
- [components/frontend/README.md](../components/frontend/README.md) ("colored link groups"),
  [modules/demo-system-app.md](../modules/demo-system-app.md) (the "red link group" that is the very
  #92 default this ADR replaces), [system/02-scope-and-phases.md](../system/02-scope-and-phases.md),
  [system/14-implementation-plan.md](../system/14-implementation-plan.md), and
  [components/frontend/connection.md](../components/frontend/connection.md) (the leader re-attach
  `linkJoin` replay this ADR makes multi-valued).
- [decisions/README.md](README.md) — the index stops at ADR-0024; sweep 0025–0031 in, and add
  *amends* to the Format vocabulary (ADR-0022/0023 already use it).

*Implementation slices.* This is too large to land as one change — it touches the bus, the window
proxy, the workspace document, the move protocol, two new controls, a cross-window modal mode, and
the metric catalog on both sides. The ordering constraint that shapes the list is that **nothing may
half-flip the model**: between two MRs, linking either works the old way or the new way, never
neither.

1. **Identity.** Mint-if-absent at every path that makes a panel live; both framework-state guards
   (`asPanelFramework` **and** `restoreFragment`'s reconstruction) carrying `instanceId`;
   `instanceId` added to `MoveCapture` and applied by `openFromCapture`; the `panelRefused` variant
   with its source handler; the timeout re-mint. (`linkSources` waits for slice 3, where the field
   first exists — slice 3 must revisit both guards, `MoveCapture` and `parseMovePayload`.) `linkChannel` **stays** in
   the capture — removing it here would drop channel membership across a move while channels are
   still the live model, regressing T4 for two slices. Linking behaviour is otherwise unchanged, so
   this slice is provable on its own, against these criteria: an id survives a **reload**
   (`closePanel` + `openWith` keeps the entry, via the coalesced reconcile); survives a
   **save/restore** round trip through **both** guards; survives a **move**; a **refused** adopt
   reopens at the source with the **same** id and a working save path; a **timed-out** move reopens
   with a **different** id (and, from slice 3, its `linkSources` intact); and a **legacy document** mints one for
   every restored panel and persists them.
2. **The bus and the proxy, additively.** Set-valued membership in `link-bus.ts` **and** `client.ts`
   (including the leader re-attach replay), the emitter-channel seam across the worker boundary, and
   the source identity on `onContext`. Two things must **not** flip here. `broadcast` must not yet ADDRESS
   `panel:<I>` — doing so while membership is still colours would send every emit to a channel
   nobody has joined and take every existing link silent between two MRs. (It does stop *inferring*
   its channel from membership, which is the seam above; naming and addressing are separate steps.) And making `join` additive removes the implicit
   leave-the-prior-channel that is what makes a **colour switch** work — so while the palette is
   still the model, `set` becomes an explicit leave-then-join on both sides and in the re-attach
   replay, or a panel ends up in two colours at once, receiving from both. Channel **destruction moves to slice 3**,
   with the thing that creates the need for it: a channel is keyed on `panel:<I>`, so nothing here
   could call it, and the retention leak it closes does not exist while there are six palette
   channels. Landing it now would ship an API with no caller and no test able to kill it — and
   wiring "panel closed ⇒ destroy its channel" against a *colour* channel would drop every other
   member's retained context.
3. **Edges replace channels.** `broadcast` addressing `panel:<I>`, the channel **destroy** signal
   with its three cases and the owner-port fallback reap — plus the case destroy does NOT cover: a
   channel created by a `broadcast` with no members can never reach the idle-drop, which only runs
   when a membership is removed, and `broadcast` is reachable from any window with an arbitrary
   channel string in a worker that outlives every tab. Also `linkSources` in the document, the emit-gate removal, the computed fan-in overlay, saver-side pruning,
   `defaultLinks`, `linkChannel` out of the capture, and the palette removed. This is the slice that
   flips the model, and it must land **with slice 4** — between the palette going and the controls
   arriving there is no way to create a link at all, and `defaultLinks` alone would leave the
   feature untestable by hand.
4. **The controls.** `chrome.link-panel` (list, disambiguated candidates, capability states) and
   `chrome.unlink-panel` with the cut predicate, its stamp, discharge and expiry. Also the
   at-a-glance cue: the tab dot renders a channel that slice 3 deletes, so the non-colour "follows N
   panels" indicator is rebuilt here rather than left to nobody. The "Pick on screen…" entry is **not**
   present at all until slice 5, rather than shipping disabled: an entry that never becomes clickable
   within a slice is a promise the UI cannot keep, and the list is a complete route to a link without
   it.
5. **Pick mode.** The lease/nonce protocol, the labelled overlay and `inert`, the six termination
   paths, the intra-window local path; the list entry is enabled. Acceptance, since six termination
   paths and a cross-window modal mode do not fit in one sentence:
   - `Cancel` in a **non-requesting** window ends the **requester's** pick — an inbound `end` naming
     a live pick is authoritative, not cosmetic. (Dismissing locally does not even hold: a heartbeat
     installs into an empty slot, so the overlay returns within 5s.)
   - a `picked` arriving **after** an `end` creates **no** edge. The nonce alone does not cover this
     — a cancel in window C and a click in window B race, and the late `picked` carries a *matching*
     `pickId`. The guard is "is there a live pick", the drag's `consumed` shape.
   - a pick whose **sink** panel closed or moved mid-pick creates no edge and refuses in the `ack`;
     the sink is re-identified by `instanceId`, not by panel id.
   - the overlay's Cancel does **not** also pick the panel beneath it (`elementsFromPoint` returns
     the whole hit stack).
   - a window **opened mid-pick** joins the mode off the heartbeat, and its Cancel works.
   - an **intra-window** pick — the case the sender-excluded broadcast does not cover.
   - a click on a panel that **emits nothing** is refused where it happened, with the reason.
6. **Observability and docs.** `client.link.sources` server-first, the old catalog entry and
   `LINK_CHANNELS` deleted, and the doc sweep above.

> **The plan record above is what was BUILT, not what now ships.** #173 swapped the two controls
> after user feedback (see the Correction under §Controls): `chrome.link-panel` is a button that
> starts the pick, the candidate list moved to a sibling `chrome.link-panel-from-list` in the
> overflow menu, and the "Pick on screen…" entry that slices 4 and 5 are written around no longer
> exists — the sentinel it needed went with it. The slices are left as they were executed, because
> rewriting them would erase why the pick was additive at the time.

*Tests the gate specifically asked for*, beyond the obvious: the **same panel id open in two
windows**, linked to one of them, asserting the other does not follow; a **cross-window move** with
inbound *and* outbound edges; leader-fallback re-attach with **two** sources; a remote cut asserting
the peer **stops receiving**, not merely that the document changed; a cut that survives **saver
succession** and one that survives the target window **reopening before the next save**; a killed
requester leaving **no stuck overlay**; `Escape` in a window that did not start the pick; and an
intra-window link (the case the sender-excluded broadcast does not cover).
