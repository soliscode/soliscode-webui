# Themes

**Phase:** MVP (hierarchical color tokens, built-in + app + user-owned themes, live switching, light/dark, density axis, WCAG 2.1 AA); Phase 2 (theme sharing)

## Summary

Theming has two **independent axes**: **color** and **density** (compact/normal/spacious). The
color axis is a **three-tier token hierarchy** so a theme can be restyled from ~12–15 seed colors
yet tweaked down to per-panel detail, resolved at runtime through CSS `var()` reference chains
(ADR-0017). Themes are **first-class, user-owned entities**: users create, copy, modify, save, and
live-switch their own color themes; built-in and app themes are read-only sources to copy from.
Architecture: [../system/05-frontend-architecture.md](../system/05-frontend-architecture.md)
(theming); component: [../components/frontend/theme-engine.md](../components/frontend/theme-engine.md);
metadata: [../system/07-metadata-schema.md](../system/07-metadata-schema.md).

## User stories

- As a user, I run dark + compact on my trading rig and light + spacious on my laptop, switching
  each axis independently.
- As a user, I copy the built-in "dark" theme, nudge a few seed colors to match my desk's house
  style, save it as "My Dark", and it follows me to any device.
- As a power user, I drill in and set the grid's up/down colors and the chart axis color exactly,
  without touching anything else.
- As an app author, I ship a branded color theme in metadata using the same token hierarchy.
- As a user with my OS in dark mode, the app follows automatically if I want it to.

## Functional behavior

### Two axes

- T1. The active appearance is the pair `(colorTheme, densityTheme)`; every combination of a color
  theme and a density theme is valid — the axes share no tokens. Density (`--sc-row-height`,
  `--sc-pad`, font-size scale) is unchanged by this spec and remains a separate pick.

### Color token hierarchy (three tiers)

- T2. **Tier 1 — primitive/reference.** ~12–15 **seed** colors, each generating a tonal **ramp**
  (e.g. `--sc-ref-neutral-{50..950}`, `--sc-ref-brand-*`, and status seeds positive/negative/
  warning/info/critical), plus a curated **categorical data-viz** palette
  (`--sc-ref-series-1..N`) — a flat, distinguishable, colorblind-considerate ordered list, **not**
  a ramp. Ramps are generated from seeds in a perceptual space (OKLCH/HCT) at author/save time and
  emitted as concrete values (no runtime `oklch()` dependency); built-in themes may hand-tune steps.
- T3. **Tier 2 — semantic/system.** General tokens used by all fields and panels (`--sc-color-bg`,
  `--sc-color-surface`, `--sc-color-text`, `--sc-color-border`, `--sc-color-positive`,
  `--sc-color-negative`, severity, flash, `--sc-up`/`--sc-down`). Each **defaults from a primitive
  ramp step** via `var()`. **Light/dark is expressed here**: a semantic token maps to different
  ramp steps per mode over the shared primitive ramps.
- T4. **Tier 3 — component.** Panel/view-specific tokens (`--sc-grid-up`, `--sc-grid-cell-bg`,
  `--sc-chart-axis`, …), each **defaulting from a semantic token** via `var()`.
- T5. **Override at any tier.** A theme overriding only the ~12–15 seeds reskins everything (the
  defaults cascade); overriding a semantic or component token tweaks precisely that. Because tiers
  are `var()` chains, overriding any tier cascades to lower tiers automatically with no recompute.

### Themes as user-owned entities

- T6. **Provenance.** Three sources, all using the same token schema: **built-in** (framework),
  **app** (Application Definition `themes[]`), and **user** (created/copied). Built-in and app
  themes are **read-only**; a user **copies** one to get a private, editable theme.
- T7. **Create / copy / modify / save.** A user creates a new theme or copies any visible theme,
  edits it in the theme editor at any tier (seeds for a fast reskin, or semantic/component for
  detail), and saves it. Users may **modify only themes they own**; built-in/app themes can be
  copied but not edited in place.
- T8. **Persistence.** User themes persist server-side per **(user, app)** — owner-scoped by
  subject id and keyed by app so a theme made in one app isn't surfaced in an unrelated one — via
  the Theme service ([../components/backend/repository-and-audit.md](../components/backend/repository-and-audit.md));
  they apply on any device at login. Theme selection (which color + density theme is active) is a
  global-scope setting ([settings.md](settings.md)).
- T9. **Live switching.** Selecting a theme — built-in, app, or user — applies immediately to all
  open windows via the settings event bus, with no reload or resubscribe (a `:root` variable swap;
  see T13). Editing a token in the editor previews live the same way.
- T10. **Sharing (Phase 2).** Sharing a user theme is additive and uses one "share an owned
  resource" primitive (shared with workspaces) with **copy semantics** — the recipient gets an
  owned copy, never a live reference. App-wide availability is an admin promotion of a theme into
  app metadata, distinct from peer sharing.

### Surfaces and behavior

- T11. **User selection**: color and density are global-scope settings in the settings dialog
  ([settings.md](settings.md)) — two independent pickers with live preview. The color picker lists
  built-in, app, and the user's own themes; manage actions (new/copy/edit/save/delete, edit/delete
  only on owned themes) open the theme editor.
- T12. **AntD chrome** (menus, dialogs, forms, toasts) and **ECharts** derive from the **semantic
  tier** in `@soliscode/theme` — the only consumers that need mapping; nothing else imports AntD/
  ECharts theme APIs (contains risk R8). Data components read `--sc-*` variables (and a JS mirror
  for canvas charts) directly.
- T13. Applying a theme writes the merged token map onto `:root` of every window — a variable swap,
  never a stylesheet swap or React re-render of panel content (L3, R2). One repaint.
- T14. **OS sync**: an optional setting (`Follow OS light/dark`, default on) binds the color axis to
  `prefers-color-scheme`, choosing the app's designated default light/dark theme; manual selection
  turns sync off.
- T15. **Contrast (Q5)**: built-in themes meet WCAG 2.1 AA, validated at the **semantic tier**
  (text/background and status pairs); CI runs automated contrast checks. App- and user-authored
  themes get a publish/save-time contrast lint (warning, not rejection).
- T16. Flash/up/down and severity colors are tokens, so **colorblind-friendly** variants are a
  theme: swapping the positive/negative seeds (e.g. blue/orange for green/red) restyles all up/down
  and status usage.

## Non-functional notes

- Q5 (WCAG 2.1 AA contrast in built-in themes; focus styling is part of the token catalog). L3
  (theme switch and live edits are root-level variable swaps, one repaint; no data-plane work).
  R2 (variable-based CSS = zero per-frame theming cost). Q4 (theme create/copy/modify/save/select
  audited as user actions, doc 10). Q1 (theming/generation tooling OSI-licensed).

## Metadata/config surface

`themes[]` per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): each theme has
`id`, `kind` (`color`/`density`), `mode` (light/dark, color only), and a tiered `tokens` block —
`ref` (seeds + categorical), `semantic`, and `component` maps whose values may be literal colors or
references to a higher tier (`{ref.brand.600}` ⇄ `var(--sc-ref-brand-600)`). App may set default
theme ids. Built-in themes ship with `@soliscode/theme` in the same shape. **User themes use the
identical schema but persist via the Theme service, not the Application Definition.** The theme
pickers and OS-sync flag live in the global settings scope.

## Out of scope

- Per-panel-instance theme overrides beyond the component-token tier (whole-app theming; component
  tokens are per view-type/panel-type, not per individual panel instance).
- Making the **density** axis user-authored (users pick built-in densities; the user-authored,
  hierarchical model is the **color** axis only — density could adopt the same ownership model later).
- High-contrast forced-colors mode certification (tracked, not MVP-gating).
- Theme **sharing** between users and admin app-wide promotion (Phase 2).
