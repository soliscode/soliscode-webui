# Settings Framework

**Phase:** MVP (cross-session conflict handling: Phase 2)

## Summary

One settings framework serves the whole client: a registry of typed setting declarations keyed by
scope, a cascade that resolves effective values, a global settings dialog, per-panel settings
menus, server persistence, and live propagation. Views contribute settings via metadata or code
registration. Architecture:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) (settings
framework).

## User stories

- As a user, I open Settings from the window menu and find everything — app, theme, sounds, and
  each view type's options — in one dialog.
- As a user, I tweak one watchlist's flash duration from its panel gear menu without affecting
  my other watchlists.
- As an app author, I declare a setting in the view's metadata and it appears in both the global
  dialog and the panel menu.

## Functional behavior

### Model and cascade

- T1. A setting declaration has: id, type (the forms field catalog — string, enum, integer,
  number, decimal, boolean — plus framework types color, duration, soundRef, with bounds/values),
  default, title/description, optional `sensitive` (masked + audit-redacted, T12), and allowed
  `scopes` ([../components/frontend/settings-framework.md](../components/frontend/settings-framework.md)).
- T2. Scopes and resolution cascade, most specific wins:
  **panel → view-type → app → global → declared default**. `panel` = one panel instance
  (stored in panel view state), `view-type` = all panels of a view, `app` = the application,
  `global` = the user across applications.
- T3. Sources of declarations: (a) framework built-ins (theme pair, OS sync, sounds master/per
  class, notification options); (b) app-level `settings[]` in the Application Definition;
  (c) per-view `settings` blocks in metadata; (d) code registration by built-in or custom
  components at startup. All four land in the same registry and are indistinguishable to the UI.
- T4. Each declaration lists which scopes it supports (e.g. `"scopes": ["panel", "global"]`);
  the UI only offers a setting at its declared scopes.

### Surfaces

- T5. **Global settings dialog**: opened from the top-level window menu (`builtin: settings` menu
  item) in any window; sections per registry category — General (app + global), Appearance
  (themes), Sounds & Notifications, and one section per view type that contributes settings.
  Search across setting titles. Fields render via the forms field catalog.
- T6. The global dialog edits values at `view-type`, `app`, and `global` scopes; a value
  overridden at a narrower scope is indicated with a "reset to inherited" affordance.
- T7. **Panel settings menu**: the panel-header gear ([layout-and-windowing.md](layout-and-windowing.md)
  T5) lists the view's `panel`-scope settings plus "Reset view state" and a link to the view-type
  section of the global dialog.
- T8. Changing a value writes to the chosen scope only; clearing an override falls back through
  the cascade.

### Persistence and propagation

- T9. `global`, `app`, and `view-type` values persist server-side per user via the
  workspace/settings messages (`WS_*` family,
  [../system/08-protocol.md](../system/08-protocol.md)); `panel` values persist inside the
  panel's view state in the Workspace. Writes are debounced and optimistic with rollback on
  server rejection.
- T10. Changes propagate live: a settings event bus (worker-fanned to all windows) notifies
  subscribers of effective-value changes per scope chain; consumers (theme engine, grids, sound
  player) apply without reload. A panel sees a change if and only if its effective value changed.
  *Implemented (#99)* for `global`/`app` scope, same session, with **no protocol change**: on a
  **confirmed** `WS_RESULT` for a mutation of a syncable resource kind (`settings`), the SharedWorker
  fans a `resourceChanged {resource, id, document}` to every **other** window (origin-excluded — the
  writer already applied it optimistically). The connection settings store reconciles the pushed
  document **per setting id** — adopting the remote's non-dirty ids, dropping remote-removed non-dirty
  ids, and preserving this window's unconfirmed local edits (so a concurrent unrelated edit is never
  lost) — then hands the merged set to the service, which re-notifies watchers. A rejected write (empty
  `WS_RESULT`) fans nothing. `panel`/`view` scope rides the Workspace document and is out of scope here.
- T11. Multi-session behavior (MVP): server stores last write per scope key (last-write-wins);
  other live sessions pick changes up on next fetch, not via push. Phase 2 adds sync conflict
  handling per [../system/02-scope-and-phases.md](../system/02-scope-and-phases.md).
- T12. Setting changes are audited as user actions (`ACTION_LOG`) with setting id, scope, and
  new value (values of `sensitive`-marked settings redacted).
- T13. Unknown persisted settings (declaration removed by a metadata update) are retained but
  hidden, and dropped after a grace period — never an error.

## Non-functional notes

- L3 (dialog interaction while streaming; propagation is low-rate chrome traffic), Q4 (audit),
  Q5 (the dialog is fully keyboard-navigable; generated fields carry labels/ARIA per
  [forms.md](forms.md)), O4 (new metadata versions can add settings live).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): app-level `settings[]`
and per-view `settings` blocks — JSON-Schema-subset declarations with `scopes`, defaults, bounds,
and UI hints (title, category). Framework built-ins are code-registered with the same shape.

## Out of scope

- Org/role-level administered settings and lockdown policies (future admin capability).
- Import/export of settings profiles.
- Real-time push of settings changes between concurrent sessions (Phase 2).
