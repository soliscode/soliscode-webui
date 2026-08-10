# ADR-0018 — Panels as app-arranged layouts of typed views

**Status**: Accepted
**Date**: 2026-06-21

## Context

The original metadata model declared top-level **views**, each carrying a `panelType`
(`table | chart | form | editor | composite | custom`), and a panel was "one view instance docked
in a layout." Multi-view surfaces (a trade ticket showing a quotes table above an order form; a
chart beside its underlying grid) were expressible only through a special `composite` panel type
that laid out child views per its own config — a one-off widget rather than a general layout
primitive, and awkward for arbitrary nesting.

Two forces drove a change of direction:

- **Apps need curated multi-view panels.** A trade panel's table-over-form arrangement is part of
  the application's design; the user should not be able to scramble the views *within* it. Users
  still get full freedom to dock, tab, float, and resize panels (ADR-0008).
- **One uniform model beats a special case.** "Panel = one view + a `composite` escape hatch" has
  two concepts where one suffices.

Constraints from the existing design: a panel is the unit of docking, cross-window move, link
channel (ADR-0016), and workspace state, so a multi-view surface must move/dock/link/persist as a
single unit. The SWP protocol must not change (the metadata `definition` is an opaque string in
the frame; subscriptions are per table — doc 08).

## Decision

A **panel** is a dockable unit that lays out one or more **views** via an application-defined
**split tree** (rows/columns with relative sizes). A **view** is a typed leaf
(`table | chart | form | editor | custom`) binding a table or command. Specifically:

- Metadata declares `panels[]`. Each panel declares **exactly one** of a `view` (single-view
  shorthand) or a `layout` (a split tree: `{ direction, children: [{ size, view | children }] }`).
- The **application** owns the intra-panel arrangement; the **user cannot** rearrange views within
  a panel (only dock/resize panels).
- The `composite` panel type is **removed** — nesting splits subsume it.
- View ids are unique within a panel (defaulted to `view0`, `view1`, … in document order);
  per-view workspace state is keyed `<panelId>/<viewId>`.
- ~~Menus open panels via `open-panel` / `panel`.~~ **Amended by ADR-0022** (metadataVersion
  1.1): the `open-panel` menu item type is removed; panels open via the panel-catalog dialog
  ("Add Panel") or contextual `target.openPanel` actions.

## Alternatives considered

- **Keep flat top-level views + a `composite` type.** Rejected: `composite` is a special-case
  widget, not a general layout; arbitrary nesting and per-leaf sizing were clumsy, and the
  two-concept model (view vs composite-of-views) carried no benefit over a uniform split tree.
- **User-rearrangeable intra-panel layout.** Rejected: applications want curated multi-view panels
  (a trade ticket shouldn't be user-scrambled). Users retain full docking freedom at the *panel*
  granularity, which covers the real need.
- **Model each multi-view arrangement as a separate Dockview group instead of one panel.**
  Rejected: panels are the unit of move, link-channel membership, and workspace persistence; a
  "trade" surface must dock, move, link, and save as one unit, which a loose group does not
  guarantee.

## Consequences

- **Positive:** multi-view panels (e.g. quotes + order form) become first-class and app-curated; a
  single uniform layout primitive replaces the `composite` special case; per-view state keying is
  explicit and collision-free (one monotonic counter assigns document-order default ids, and the
  Metadata Service rejects duplicate view ids within a panel).
- **Supersedes part of [ADR-0008](adr-0008-dockview-layout.md):** panels are no longer "view-host
  components instantiated by the app shell"; a panel now hosts a *layout tree of views*, and each
  leaf view is the host component resolved by its `type`. ADR-0008's choice of Dockview as the
  docking engine is unaffected.
- **Protocol unchanged:** a leaf view subscribes by its bound `table_ref` (doc 08); the word
  "view" stays overloaded (a client leaf view vs the server-side View-Engine view), now noted in
  doc 08.
- **Follow-ups:** settings scoping gains a `panel` scope (whole panel) and a `view` scope (per
  leaf, keyed `panelId/viewId`), with panel-scope values persisted in `panels[panelId].framework`
  (settings-framework.md); per-view role-gating is intentionally **not** modeled — `requiredRoles`
  stays panel-level, with server-side per-table/command authorization still enforced at
  subscribe/command time (doc 07).

Specs: [05-frontend-architecture](../system/05-frontend-architecture.md),
[07-metadata-schema](../system/07-metadata-schema.md),
[layout-manager](../components/frontend/layout-manager.md),
[app-shell](../components/frontend/app-shell.md).
