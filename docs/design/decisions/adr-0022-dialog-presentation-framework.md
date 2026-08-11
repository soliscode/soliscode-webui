# ADR-0022 — Dialog presentation framework; panel access consolidates on the catalog dialog

**Status**: Accepted (gated by the design-reviewer stand-in 2026-08-10; retroactive Codex review discharged 2026-08-10)
**Date**: 2026-08-10
**Amends**: ADR-0018 (the "Menus open panels via `open-panel`" decision bullet), ADR-0019 (the
Phase-A menu-migration lowering of `open-panel` items). **Extends** ADR-0015 (first
`metadataVersion` minor: 1.0 → 1.1).

## Context

Framework dialogs are ad-hoc today: Themes and Settings are AntD modals hard-wired into the
topbar, the panel catalog is fixed chrome (a permanent left sidebar), and `menus[]` metadata
carries `open-panel` item lists that duplicate the catalog's content. Three consequences:

- Two projections of `panels[]` (menu items + catalog) must be kept in sync by every app author,
  and the demo's menu is nothing but a panel list.
- Every dialog bakes in one presentation. Users on wide trading desktops want persistent
  side-drawer dialogs; users who pop panels to other monitors (multi-window, #34) want dialogs
  they can move independently; neither is expressible.
- The fixed catalog sidebar spends ~200 px of horizontal space whether or not the user is
  arranging panels (issue #108, atlas region 2.6).

## Decision

1. **A dialog presentation framework** (`dialogs.md`). The framework owns a **fixed dialog
   table** — `dialog.sc-panel-catalog`, `dialog.sc-settings`, `dialog.sc-themes` this phase —
   mirrored in the client interpreter and the server `MetadataValidator` exactly like
   `CHROME_CONTAINERS` (ADR-0019), pinned by a new shared fixture corpus
   `metadata/vectors/dialogs/`. `dialog.sc-*` ids are framework-reserved (doc 07). Each entry
   fixes the dialog's **presentation ceiling** and framework default:

   | Dialog | Ceiling | Default |
   |---|---|---|
   | `dialog.sc-panel-catalog` | floating, drawer-right, drawer-left | drawer-right |
   | `dialog.sc-settings` | floating, drawer-right, drawer-left, window | floating |
   | `dialog.sc-themes` | floating, drawer-right, drawer-left, window | floating |

   The four presentations: `floating` (the traditional dialog over the content), `drawer-right`
   / `drawer-left` (full-window-height slide-ins above other content), `window` (a top-level OS
   window, independently movable — a **new dialog-only boot mode** over the #34 secondary-window
   mechanics, see 7).

2. **User choice rides the settings cascade.** The **interpreter** (not a code registry) emits a
   `dialog.<id>.presentation` setting declaration per known dialog — enum of the *effective*
   allowed set, `[global, app]` scopes — into the same metadata declaration set as
   `chrome.<container>.labelStyle`, so `setMetadataDeclarations` re-emission on
   `METADATA_UPDATE` and stored-value revalidation (an out-of-range stored choice is discarded)
   come for free from the existing settings-service behavior. The `dialog.*` id namespace joins
   `chrome.*`/`theme.*` as reserved. A **"present as" switcher in the dialog chrome** writes the
   setting at `app` scope (a deliberate choice: the switcher is an in-app affordance; a global
   preference is set — or reset — from the settings surface). Resolution: user setting → app
   metadata default → framework default.

3. **Metadata narrows per dialog.** A new optional doc-07 top-level block
   `"dialogs": { "<dialog-id>": { "presentations": [...], "default": "..." } }`. Validation, in
   BOTH languages against the mirrored table: `presentations` must be a non-empty subset of the
   ceiling containing **at least one non-`window` entry**; `default`, when present, must be in
   `presentations`; when absent, the effective default is the framework default if still
   allowed, else the **first entry of the effective list in canonical order** (`floating`,
   `drawer-right`, `drawer-left`, `window`) — resolution can never land on "no presentation".
   An unknown dialog id is ignored (forward-compatible, matching the `chrome` container rule).

4. **`open-panel` leaves the `menus[]` contract at `metadataVersion` 1.1** (ADR-0015's first
   schema minor). Publish-time: `validateMenus` gains a menu-item-type **allow-list**
   (`builtin`, `separator`) **applied only to documents declaring 1.1** — a 1.1 document with an
   `open-panel` (or any unknown) item fails validation with an error naming the type; a document
   declaring **1.0** still validates under 1.0 rules, where `open-panel` is legal and unknown
   types pass silently (already-published documents are immutable and keep being served;
   ADR-0015). Version rules themselves are now explicit (extending ADR-0015): the server
   validates only known `metadataVersion`s and **rejects an unknown one at publish**; the client
   tolerates an unknown **minor** within a known major (interpreting with the rules it knows)
   and hard-errors only on a **major** mismatch — so a 1.1 publish mid-rollout never error-walls
   an older deployed client (a 1.1 document contains nothing an older interpreter must reject).
   Runtime:
   the client interpreter **drops `open-panel` items in any document regardless of declared
   version** — the whole item, with a console error naming the type — so a legacy stored 1.0
   document degrades to a thinner menu rather than a broken shell (the hard error screen stays
   reserved for `metadataVersion` incompatibility, app-shell.md). The ADR-0019 lowering of
   `open-panel` items into `legacy-menu:*` actions is removed with the item type; lowering of
   `builtin` items is unchanged. Scope: this covers the **menus[] item type only** — the actions
   framework's `target.openPanel` (ADR-0019: row actions, toolbars, `menuLocation` placements)
   and the notification wire-level action type `"open-panel"`
   (`NotificationAction.type`, notification-center.md) are both untouched.

5. **The panel catalog becomes a dialog** (`dialog.sc-panel-catalog`); the fixed sidebar is
   removed and the dock absorbs its width. `window` is deliberately excluded from its ceiling:
   click-to-add targets "the active dock group", which has no defined meaning from a detached
   OS window; and the catalog's drag-out (see 6) is an in-window HTML5 drag into the dock's
   drop targets — the #102 cross-window machinery is keyed to Dockview *tab* drags and does not
   apply to an external drag source. The catalog dialog lists `panels[]` — plus the framework's
   synthetic notifications panel entry, which moves with the list — showing `icon` and
   `description` when declared (two **new optional additive `panels[]` fields**, validated both
   languages, pinned in `metadata/vectors/panels/`) and title-only otherwise. The drawer stays
   open across adds
   (arranging several panels is the point); `floating` closes on add.

6. **Catalog drag-out is NET-NEW capability, not preserved behavior** — the current sidebar is
   click-only (`chrome.tsx` renders plain buttons; no drag source exists). This phase adds: each
   catalog item is an HTML5 drag source carrying its panel id (drawer presentations only — a
   floating catalog is a masked modal above the dock, so its entries are click-only); the dock host wires Dockview's
   external-drag surface (`onUnhandledDragOverEvent` / `onDidDrop`) to accept it and open the
   panel at the indicated position (the same positions Dockview offers native tab drags: group
   edge splits + tab-strip insertion). Same-window only. Click-to-add opens in the active group,
   as the sidebar does today.

7. **"Add Panel" is a builtin action named `add-panel`**: label "Add Panel", icon token `plus`
   (**added** to the built-in icon registry — it does not exist today and an unregistered token
   renders the fallback glyph), description "Add a panel to the layout", rendered via
   `LabeledAction` under `chrome.topbar.labelStyle`, fixed in the topbar immediately left of
   Settings. `add-panel` joins `SUPPORTED_BUILTINS` (Java) and `BUILTIN_ACTION_DEFAULTS` (TS)
   and the actions fixture, so metadata `menus[]`/`actions[]` may also reference it. Builtins
   are the only way to open dialogs this phase; a general metadata dialog target is future work.

8. **The `window` presentation is a dialog-only boot mode.** A new URL directive
   (`#swpDialog=<dialogId>`) consumed **inside the shell's existing directive path**
   (app-shell.tsx already reads `#swpWindow`/`#swpRestoreKey` there; app entries stay thin and
   need no adoption) mounts a **dialog-only root** — connection + auth + theme bridge, no
   LayoutHost, no window-registry publication, no identity lock, no workspace participation —
   so a dialog window is never a panel-move target, never a drag drop-overlay host, never in
   the restore prompt (layout-and-windowing.md T14). One detached instance per dialog id
   session-wide: the opener uses a **stable window name** (`sc-dialog-<id>` scoped by the
   workspace fence) so a re-`open()` from any window targets and reuses the existing window
   (browser named-target semantics — the reliable focus path); a broadcast focus-request rides
   the window channel as best-effort assist (its presence payloads carry the same
   `appId:workspaceId` scope fence as all window-broadcast traffic, so same-origin windows of
   another app/workspace never collide). Lifetime is explicit, not assumed: a `window.open`
   child outlives its opener, so the dialog window **closes itself** on the session boundary
   (its own connection client observes logout/expiry) and when the **last non-dialog window
   closes** (dialog windows do not count for the T11 last-window prompt, and must not outlive
   the app they belong to). If `window.open` is blocked, fall back to the first non-`window`
   entry of the effective list **in canonical order** and raise a client notification.

## Delivery (slices)

The emitted `dialog.*` enums are **host-gated**: a presentation appears in a dialog's emitted
enum (and its switcher) only once its host exists — `window` joins the emitted sets in slice 4,
and the catalog's declaration is emitted from slice 3 when the dialog itself lands. The
ceilings in §1 are the end state; no slice ever offers a presentation with nothing behind it.

1. **Metadata 1.1 contract**: version bump + the version-rule bullet in doc 07 (unknown-version
   rejection server-side, minor-tolerance client-side); menu-item allow-list + `open-panel`
   rejection at 1.1; `dialogs` block validation against the mirrored table;
   `panels[].icon/description` (pinned in `metadata/vectors/panels/`); server-side
   reserved-namespace rejection for `chrome.*`/`theme.*`/`dialog.*` in `settings[]` (new —
   today reservation is a client-side silent drop only); interpreter drop-path + `dialog.*`
   emission; `metadata/vectors/dialogs/` + updated actions fixture — including a **client-side
   menu arm** (a new `client.menuItems`-style expectation) with a 1.1 server-rejection case AND
   a 1.0 case that is server-valid while the client arm shows the `open-panel` item dropped;
   in-repo metadata (demo, dev-harness ×2) migrated to 1.1 with builtin-only menus.
2. **Dialog host**: floating + drawers + present-as switcher + settings-form `ui.group`
   rendering (the "Dialogs"/"Chrome" groups become real — today grouping is declared but
   unrendered); Themes + Settings migrate onto the host.
3. **Catalog dialog + Add Panel**: `add-panel` builtin, sidebar removal, catalog dialog content
   (icon/description), drag-out via Dockview external DnD + the `openPanel` position seam
   (layout-manager.md); e2e migration (specs that open panels via menu/catalog).
4. **Window presentation**: the `#swpDialog` directive consumed **inside the shell's existing
   directive path** (app entries stay thin and unchanged, app-shell.md), single-instance focus,
   session-boundary self-close, popup-block fallback, `window` joins the emitted enums; e2e
   where the harness allows.

## Consequences

- App authors declare panels once (`panels[]`); the menu projection is gone. New 1.1 documents
  fail fast at publish if they still declare `open-panel`; stored 1.0 documents keep serving and
  degrade gracefully at runtime (dropped items, console error). The in-repo definitions migrate
  in slice 1, which also makes "what does an empty menu bar render" concrete: `menus[]` with
  only prunable items collapses per the existing `MetadataFilter` rules, and a menubar with no
  menus **and no global actions is omitted entirely** (amended by #110 — originally "renders
  empty"; an empty padded landmark served no one) — the Add Panel affordance is framework chrome and always present.
- `MetadataFilter.pruneMenus`'s panel-reference pruning becomes dead at 1.1 (no menu item can
  reference a panel); it is retained for stored 1.0 documents and marked for removal when 1.0
  support is dropped (metadata-service.md).
- Themes and Settings share one presentation mechanism with the catalog from slice 2 on; the
  command-form host, the intent-disambiguation picker, `mode:"submit"` confirms, and the
  restore prompt are **not** known dialogs this phase — the "one floating at a time" rule
  applies only to known dialogs, so an open command form is never closed by opening
  Settings.
- The settings surface grows `dialog.*` declarations grouped under "Dialogs" — real grouping,
  delivered in slice 2, replacing today's flat list.
- Layout persistence is untouched: a dialog's open/closed state is transient; only its
  presentation choice persists, as a setting, not workspace state.
