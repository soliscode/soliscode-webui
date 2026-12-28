# Themes

**Phase:** MVP (hierarchical color tokens, built-in + app + user-owned themes, live switching, light/dark, density axis, WCAG 2.1 AA); Phase 2 (theme sharing)

## Summary

Theming has two **independent axes**: **color** and **density** (compact/normal/spacious). The
color axis is a **two-tier-editable semantic palette** (ADR-0020, refining ADR-0017): a theme is
restyled by setting ~15 AntD-v5-aligned **semantic anchors** (the editable layer), which the
**component tokens** (table/dock/form/chart, plus the finance up/down/flash domain tokens) alias by
default; an optional Tier-0 seed→ramp (OKLCH) path remains for generated brand ramps. Resolved at
runtime through CSS `var()` reference chains. Themes are **first-class, user-owned entities**: users
create, copy, modify, save, and live-switch their own color themes; built-in and app themes are
read-only sources to copy from.
Architecture: [../system/05-frontend-architecture.md](../system/05-frontend-architecture.md)
(theming); component: [../components/frontend/theme-engine.md](../components/frontend/theme-engine.md);
metadata: [../system/07-metadata-schema.md](../system/07-metadata-schema.md).

## User stories

- As a user, I run dark + compact on my trading rig and light + spacious on my laptop, switching
  each axis independently.
- As a user, I copy the built-in "dark" theme, adjust a few of the ~15 semantic anchors to match my
  desk's house style, save it as "My Dark", and it follows me to any device.
- As a power user, I drill in and set the grid's up/down colors and the chart axis color exactly,
  without touching anything else; or, for a full brand reskin, I switch on the advanced seed panel.
- As an app author, I ship a branded color theme in metadata using the same token model.
- As a user with my OS in dark mode, the app follows automatically if I want it to.

## Functional behavior

### Two axes

- T1. The active appearance is the pair `(colorTheme, densityTheme)`; every combination of a color
  theme and a density theme is valid — the axes share no tokens. Density (`--sc-row-height`,
  `--sc-pad`, font-size scale) is unchanged by this spec and remains a separate pick.

### Color token model (two-tier-editable; ADR-0020)

- T2. **Tier 1 — semantic anchors (the editable layer).** ~15 top-level `--sc-color-*` tokens —
  `primary`, `bg-base`/`bg-surface`/`bg-elevated`, `border`/`border-subtle`,
  `text`/`text-secondary`/`text-disabled`, `success`/`warning`/`error`/`info`, `selected`, `overlay` —
  AntD-v5-aligned, carrying the light/dark **values**. These are the only tokens a user edits to
  reskin the app.
- T3. **Tier 2 — component.** Per-surface **colour** tokens — `--sc-table-*`, `--sc-dock-*`,
  `--sc-form-*`, `--sc-chart-*`, and the finance domain tokens
  `--sc-up`/`--sc-down`/`--sc-flash-*`/`--sc-grid-*` — each **defaulting from (aliasing) a Tier-1
  anchor** via `var()` (e.g.
  `--sc-table-header-bg: var(--sc-color-bg-base)`, `--sc-up: var(--sc-color-success)`). Override one
  only to make an element diverge from its anchor.
  The dock's three SIZING tokens (`--sc-dock-tabbar-height`, `--sc-dock-tab-pad-x`,
  `--sc-dock-tab-gap`, #134) are NOT part of this tier: sizing belongs to the density axis, so
  they sit there with the other density literals and alias no anchor — the axes still share no
  tokens (T1), and a user colour theme never carries dock geometry.
- T4. **Categorical series palette.** A separate ramp of up to 10 distinct, colorblind-considerate
  hues (`--sc-ref-series-1..N`, brightened in dark mode) for chart series — its own palette, **not**
  an alias of the neutrals; maps onto the ECharts `color` array.
- T5. **Tier 0 — seeds (optional, advanced).** A theme may instead carry ~12–15 **seed** colors that
  generate tonal ramps (OKLCH, at author/save time, emitted as concrete values — no runtime
  `oklch()`) for a generated brand reskin; the anchors then default from ramp steps. This is the
  advanced path, not the default editing surface. Because tiers are `var()` chains, overriding any
  tier cascades to lower tiers automatically with no recompute.

### Themes as user-owned entities

- T6. **Provenance.** Three sources, all using the same token schema: **built-in** (framework),
  **app** (Application Definition `themes[]`), and **user** (created/copied). Built-in and app
  themes are **read-only**; a user **copies** one to get a private, editable theme.
- T7. **Create / copy / modify / save.** A user creates a new theme or copies any visible theme and
  edits the **semantic anchors** in the theme editor (with an optional advanced panel for seeds and
  per-component overrides), then saves it. Users may **modify only themes they own**; built-in/app
  themes can be copied but not edited in place.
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
  never a stylesheet swap or React re-render of panel content (L3, R2). One repaint. The standard
  `color-scheme` property is written alongside the tokens with the theme's mode, so native
  scrollbars and form controls follow the theme instead of the browser default (#116).
- T14. **OS sync**: an optional setting (`Follow OS light/dark`, default on) binds the color axis to
  `prefers-color-scheme`, choosing the app's designated default light/dark theme; manual selection
  turns sync off.
- T15. **Contrast (Q5)**: built-in themes meet WCAG 2.1 AA, validated at the **semantic tier**
  (text/background and status pairs); automated contrast checks of them are planned, not built. App- and user-authored
  themes get a publish/save-time contrast lint (warning, not rejection).
- T16. Flash/up/down and severity colors are tokens, so **colorblind-friendly** variants are a
  theme: swapping the success/error (up/down) anchor colors (e.g. blue/orange for green/red) restyles all up/down
  and status usage.

## Non-functional notes

- Q5 (WCAG 2.1 AA contrast in built-in themes; focus styling is part of the token catalog). L3
  (theme switch and live edits are root-level variable swaps, one repaint; no data-plane work).
  R2 (variable-based CSS = zero per-frame theming cost). Q4 (theme create/copy/modify/save/select
  audited as user actions, doc 10). Q1 (theming/generation tooling OSI-licensed).

## Metadata/config surface

`themes[]` per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): each theme has
`id`, `kind` (`color`/`density`), `mode` (light/dark, color only), and a `tokens` block — a
`semantic` map (the ~15 editable anchors, carrying values), a `component` map (overrides; each
otherwise aliases an anchor), a top-level `series` array (the categorical chart ramp), and an
**optional** `ref` (seeds) for the generated-ramp path. Values may be literal colors or references
(`var(--sc-color-*)` / `var(--sc-ref-*)`): a reference is the whole value, and a literal colour is
`#rgb`, `#rrggbb` or `rgb()`/`rgba()` (a density value is a `px` length). Anything else is refused,
since token values reach CSS and ECharts' HTML unescaped (#310; theme-engine.md, "Token values"). App may set default theme ids. Built-in themes ship with
`@soliscode/theme` in the same shape. **User themes use the
identical schema but persist via the Theme service, not the Application Definition.** The theme
pickers and OS-sync flag live in the global settings scope.

## Out of scope

- Per-panel-instance theme overrides beyond the component-token tier (whole-app theming; component
  tokens are per view-type/panel-type, not per individual panel instance).
- Making the **density** axis user-authored (users pick built-in densities; the user-authored,
  hierarchical model is the **color** axis only — density could adopt the same ownership model later).
- High-contrast forced-colors mode certification (tracked, not MVP-gating).
- Theme **sharing** between users and admin app-wide promotion (Phase 2).
