# ADR-0017 — Hierarchical Color Design Tokens and User-Owned Themes

**Status**: Accepted (refined by [ADR-0020](adr-0020-two-tier-editable-semantic-palette.md))
**Date**: 2026-06-14

## Context

The color axis (independent of the density axis, ADR-0008/themes.md) needs to be both **easy to
restyle wholesale** and **tweakable in fine detail**, and users — not only app authors — should be
able to create and customize themes. The original design modeled color as a single flat set of
`--sc-*` CSS custom properties supplied by the Application Definition, and explicitly placed
"user-built custom themes via UI" out of scope (themes.md). Two requirements change that:

1. **A hierarchy** so a new theme can be specified by changing a handful of colors, while still
   allowing per-field and per-panel overrides.
2. **User-owned themes**: users create / copy / modify / save themes, modify only their own, and
   switch live; theme **sharing** is a later, additive capability.

The existing token mechanism (CSS custom properties on `:root`, swapped live, bridged once into
AntD and ECharts) is a strong foundation and must be preserved (L3, R2 — theming is a variable
swap, never a re-render or stylesheet swap).

## Decision

Adopt the industry-standard **three-tier design-token architecture** for the color axis, resolved
at runtime through **CSS `var()` reference chains**, and make themes **first-class, user-owned,
persisted entities**.

- **Three tiers** (matching Material 3 ref/sys/comp, Adobe Spectrum global/alias/component, and
  the W3C Design Tokens Community Group format):
  1. **Primitive / reference** — ~12–15 **seed** colors, each generating a tonal **ramp**
     (neutral, brand, status seeds positive/negative/warning/info/critical), plus a curated
     **categorical data-viz** palette (a flat, distinguishable, colorblind-considerate ordered
     list — *not* a ramp).
  2. **Semantic / system** — general tokens used by every field and panel (`--sc-color-bg`,
     `--sc-color-text`, `--sc-color-positive`, severity, flash, …); each **defaults from a
     primitive ramp step** and is where **light/dark is expressed** (a semantic token maps to
     different ramp steps per mode over shared primitive ramps).
  3. **Component** — panel/view-specific tokens (`--sc-grid-up`, `--sc-chart-axis`, …), each
     **defaulting from a semantic token**.
- **Runtime mechanism: `var()` reference chains.** A semantic token is literally
  `--sc-color-positive: var(--sc-ref-green-600)`, a component token
  `--sc-grid-up: var(--sc-color-positive)`. Overriding any tier cascades down for free, at zero
  runtime cost — preserving the existing "variable swap" performance property. **DOM styling needs
  no JS resolution** (the browser resolves `var()`); the **JS bridges that cannot read `var()`**
  (AntD, ECharts, the contrast lint) consume a concrete snapshot the engine resolves once per
  apply/edit (theme-engine.md).
- **Authoring is reference-aware.** A theme document may set a token to a literal color or a
  reference to a higher tier (DTCG `{ref.green.600}` ⇄ `var(--sc-ref-green-600)`). A theme can
  override **only the ~12–15 seeds** for a fast reskin, or drill into semantic/component tokens.
  Ramps are generated from seeds in a perceptual space (**OKLCH**, or HCT) at author/save time,
  emitting concrete values — so there is **no runtime browser dependency** on `oklch()`, and
  built-in themes may hand-tune any generated step.
- **The bridge and contrast checks sit at the semantic tier.** AntD ConfigProvider and the ECharts
  theme derive from semantic tokens (stable); WCAG 2.1 AA contrast (Q5) is validated on semantic
  text/background pairs.
- **Themes are user-owned, persisted entities** (color axis only; density stays the separate
  independent axis):
  - **Provenance**: built-in (framework) and app (Application Definition) themes are **read-only**;
    editing one is **copy → a private, owner-editable theme**. Users may modify **only themes they
    own**.
  - **Persistence**: a new owner-scoped **`ThemeRepository`** in the Repository SPI family
    (ADR-0010), keyed by **`(subject id, appId)`** with the same server-side tenancy as
    workspaces/settings (doc 09) — themes follow the user across devices, scoped per app so a theme
    made in one app isn't surfaced in an unrelated one.
  - **Live switching** is the existing settings-event-bus variable swap.
  - **Sharing** is **Phase 2**, additive, and reuses one "share an owned resource" primitive with
    **copy semantics** (recipient owns a copy; never a live cross-user reference); app-wide
    "publishing" is an admin promotion into app metadata, distinct from peer sharing.

## Alternatives considered

- **Keep a single flat token set.** Rejected: it cannot express "restyle from a few seeds" nor
  per-panel tweaks; light/dark and component overrides become copy-paste of the whole set.
- **Flat primitive colors (no ramps).** Rejected: a UI needs many steps per hue (surface, border,
  hover, text, disabled), and light/dark works by remapping ramp steps — flat seeds can't supply
  them. The data-viz **categorical** palette is the deliberate exception (curated, not a ramp).
- **Resolve tiers in JavaScript at runtime.** Rejected: `var()` chains give the same cascade
  natively with zero recompute, keeping the L3/R2 variable-swap property.
- **Runtime `oklch()` / relative-color / `color-mix()` generation.** Rejected as the mechanism:
  generating concrete values at author/save time is more controllable, testable for contrast, and
  free of runtime browser-support concerns (though it stays within the A4 browser floor anyway).
- **Themes remain app-metadata-only (no user authoring).** Rejected: it fails the explicit
  user-customization requirement. Built-in/app themes remain read-only sources to copy from.
- **Live cross-user shared themes (references, not copies).** Rejected: versioning, permission,
  and "you edited yours and broke mine" complexity; copy semantics match per-user tenancy.

## Consequences

**Positive**: a quick reskin edits ~12–15 seeds; fine control drills into semantic/component
tokens — one theme document, three levels of effort. Light/dark is a semantic remap over shared
ramps. Users own, edit, copy, and live-switch themes that follow them across devices. The CSS
`var()` chain keeps theming a zero-cost variable swap.

**Negative**: more tokens and a generation step (seed → ramp) to build and test; a new client
**theme editor** surface and a new **`ThemeRepository`** + tenancy/audit surface; the metadata
`themes` schema grows to three tiers with references; built-in/app theme updates do not propagate
into user copies (copy semantics — an accepted trade).

**Follow-up obligations**: rewrite [themes.md](../features/themes.md) (hierarchy + user themes +
editor + sharing phase); update [theme-engine](../components/frontend/theme-engine.md) (tier
resolution via `var()` chains, seed→ramp generation, editor, user-theme store); extend the
`themes` metadata schema ([07-metadata-schema](../system/07-metadata-schema.md)) to three tiers
with references; add `ThemeRepository` to the Repository SPI
([repository-and-audit](../components/backend/repository-and-audit.md),
[06-backend-architecture](../system/06-backend-architecture.md)) under the ADR-0010 family and
owner-scoped tenancy (doc 09); keep WCAG AA contrast validation at the semantic tier (Q5).
