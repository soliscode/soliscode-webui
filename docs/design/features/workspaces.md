# Workspaces

**Phase:** MVP (multi-session conflict handling: Phase 2)

## Summary

A Workspace is a saved layout plus panel state: window bounds, dock trees, and per-panel
`{viewState, framework}` (`viewState` keyed per view). Workspaces are named, autosaved, stored server-side per user, and restored
to interactive state in under 3 seconds. Model:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) (layout and
windowing model); persistence via `WS_*` messages in
[../system/08-protocol.md](../system/08-protocol.md).

## User stories

- As a user, my layout is simply *there* when I log in, on any machine.
- As a user, I keep separate named workspaces ("Trading", "Risk review") and switch between them.
- As a first-time user, I get a sensible default layout defined by the application.

## Functional behavior

- T1. Workspace document shape: `{windows: [{bounds, dockLayout}], panels: {panelId: {viewState,
  framework}}}` plus name and modified timestamp. `viewState` is **view-owned**
  (schema-declared, persisted opaquely, T4); `framework` is **framework-owned** panel state the
  view cannot reset — currently `{instanceId?, linkSources?, linkKept?, settings?}` (`linkKept`, ADR-0050) (panel-linking.md,
  ADR-0028). It is owned by the user (keyed
  by subject id; server enforces owner-only access).
- T2. **Named workspaces**: users create, rename, duplicate, delete, and switch workspaces from
  the top-level window menu. Exactly one workspace is active per session; switching saves the
  current one first, then restores the target.
- T3. **Autosave**: any layout or view-state change debounces (default 2 s, max 10 s trailing)
  into `WS_PUT`. Explicit "Save workspace as…" creates a named copy. Autosave failures surface
  as a notification, retry with backoff, and never block interaction.
- T4. **Per-panel view state**: each view type declares its view-state schema in metadata; the
  framework persists it opaquely. Grids store column layout, sort, filter, search, expand state;
  charts store zoom range, legend toggles, follow mode; forms store draft values where declared
  safe. View-state writes flow through the same autosave debounce.
- T5. **Restore sequence**: fetch workspace (`WS_GET`) → open windows (restore prompt for
  secondary windows per [layout-and-windowing.md](layout-and-windowing.md) T12) → mount dock
  trees and panels with placeholders → issue subscriptions. Interactive (panels visible,
  chrome responsive) without awaiting any data (L7 < 3 s); all panels showing live data within
  L8 < 10 s. Panels that fail to hydrate show error status individually; one bad view never
  blocks the rest.
- T6. **Default workspace**: if the user has no saved workspace for the application (none, or one with
  no document body), the `defaultWorkspace` block from the Application Definition (1.24, ADR-0049) is
  instantiated: its panels open in one window and its first-run links are seeded. It runs with
  autosave suppressed, so it is meant to be saved on the user's first change (intent; not pinned by a
  test). *Future work:* "Reset to default" in the workspace menu (unbuilt).
- T7. **Multi-device / multi-session (MVP)**: workspaces are server-stored, so any device gets
  the latest state. Concurrent sessions write last-write-wins on the whole workspace document
  (each `WS_PUT` replaces it); the server returns the new revision and other live sessions are
  not force-synced mid-session. Phase 2 adds conflict detection/merge per
  [../system/02-scope-and-phases.md](../system/02-scope-and-phases.md).
- T8. A workspace referencing a view removed by a metadata major-version change restores the
  remaining panels and shows a per-panel "view no longer available" placeholder (dismiss removes
  it from the workspace on next save); restore never fails wholesale.
- T9. Workspace list, switch, save, and reset actions are audited as user actions (`ACTION_LOG`).

## Non-functional notes

- L7 (interactive < 3 s) and L8 (hydrated < 10 s) are this feature's gating SLOs, measured by the
  performance suite restoring the doc-13 reference workspace (max C2 panel count). Q4 (workspace
  actions audited). R1 (restore must not spike past the client memory budget — panels hydrate
  viewport-bounded). Workspace size is server-capped (resource limits, doc 09).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): `defaultWorkspace`
(initial layout), each view's view-state schema declaration, and view ids referenced by saved
panels. No secrets are stored in workspaces by the framework. They hold layout and view state, and view
state may hold **data values** the user entered or selected:
- a table's filter values, search text and expanded row keys;
- a record or scoped table's params (ADR-0033, ADR-0035).

Framework state may also hold a kept link's values (`linkKept`,
[ADR-0050](../decisions/adr-0050-kept-link-context.md) D3): the strings at the context paths an
application's `keep` rules read, such as an instrument's ticker.

All of it is stored owner-only with the rest of the workspace.
- **How long kept values are held:** until a followed source replaces them; while the panel stays
  unlinked, indefinitely.
- **When they are deleted:**
  - closing the panel deletes them, or dismissing its saved window;
  - closing a window keeps them;
  - deleting the workspace removes everything, but only through the API today.
- **Copies:** any copy of the workspace (T2's duplicate, doc 09's sharing by copy) carries these
  values. Whether a copy strips them is that feature's decision.

Declaring `keep` only on a rule whose paths carry nothing secret is the application author's
responsibility (doc 07).

## Out of scope

- Workspace sharing between users / role-based template push (future; storage model permits it).
- Cross-session live sync and merge of concurrent edits (Phase 2 conflict handling).
- Offline-cached workspaces.
