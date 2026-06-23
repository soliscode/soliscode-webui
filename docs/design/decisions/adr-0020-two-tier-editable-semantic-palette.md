# ADR-0020 — Two-Tier-Editable Semantic Color Palette (refines ADR-0017)

**Status**: Proposed
**Date**: 2026-06-23
**Refines**: [ADR-0017](adr-0017-hierarchical-design-tokens-user-themes.md)

## Context

ADR-0017 established a three-tier color token model (primitive **ref** seeds → ramps, **semantic**,
**component**), user-owned themes, and `var()`-chain resolution. Implementing it (M6.31) and then
running the demo surfaced three gaps:

1. **The editable layer is wrong for reskinning.** ADR-0017 made the ~12 *seeds* the thing a user
   edits (the editor regenerates ramps via OKLCH). In practice an app is reskinned by setting a small
   set of **semantic anchors** (background, surface, text, border, primary, status), not by tuning a
   tonal ramp. Ramp generation is an *advanced* capability, not the default editing surface.
2. **The vocabulary is too small + values are ad-hoc.** The shipped semantic set (~16 tokens, a
   cool-grey custom palette) is inadequate for a real app spanning tables, charts, forms, and the
   Dockview chrome — there is no elevated surface, subtle border, secondary/disabled text split,
   `info`/`warning`, selection tint, or overlay scrim, and no systematic per-surface component tokens.
3. **Components don't consume the tokens.** Most component CSS hardcoded colors (the grid
   column-menu/search/filter, chrome borders, edit tints), so dark mode is incomplete — the token
   contract ("all framework CSS reads only `--sc-*`") was not actually followed (issue #57).

The product owner supplied a concrete palette design: an Ant-Design-v5-aligned, switchable light/dark
system with ~15 semantic anchors, per-surface component aliases (tables, Dockview, forms, charts), a
separate categorical chart series ramp, and an ECharts-read-in-JS bridge. This ADR adopts it.

## Decision

Refine ADR-0017's model to a **two-tier-editable palette**, keeping the `--sc-` namespace, the
`var()`-chain resolution, and the per-window variable-swap performance property (L3/R2):

- **Tier 1 — semantic anchors (the editable layer).** ~15 top-level `--sc-color-*` tokens — the only
  values a user edits to reskin. They map ~1:1 onto **Ant Design v5 seed tokens**, so the
  `ConfigProvider` bridge is near-lossless and stays compatible with AntD's derived tokens. Values
  are AntD-v5-aligned (below).
- **Tier 2 — component tokens.** Each component token **aliases** a Tier-1 token by default
  (`--sc-table-header-bg: var(--sc-color-bg-base)`); you override one only when an element must
  diverge. Grouped per surface: **table**, **dock** (Dockview `--dv-*` bound to these), **form**,
  **chart** (structure). Domain tokens for streaming finance — price direction + tick flash
  (`--sc-up`/`--sc-down`/`--sc-flash-up`/`--sc-flash-down`, `--sc-grid-*`, `--sc-chart-up`/`-down`) —
  are retained as component tokens aliasing `--sc-color-success`/`--sc-color-error`.
- **Tier 0 — seeds (optional).** Seed→ramp OKLCH generation (ADR-0017, M6.31) is **retained as an
  optional advanced path** for brand reskins that want a generated tonal ramp; it is no longer the
  default editing surface. A theme document may carry `ref` seeds, but a theme that sets the semantic
  anchors directly needs no seeds.
- **Chart categorical series palette** is its own ramp of up to **10** distinct, roughly equiluminant
  hues, brightened in dark mode — it does **not** alias the neutrals; it maps directly onto the ECharts
  `color` array. In a theme document it is a top-level `tokens.series` array (a sibling of `semantic`,
  not nested under `ref`); the engine expands it to the resolved CSS vars `--sc-ref-series-1..N`.
- **Light/dark is expressed as the values themselves**, not (only) a ramp remap: a single-mode theme
  sets its semantic anchors to literal mode-correct colors, so a light theme and a dark theme are two
  entries. When a theme carries no `ref` seeds, `tokens()` resolves to just the semantic + component
  literals (no ramp tier); the seed→ramp tier contributes only when a theme opts into it.
- **Bridges.** `deriveAntdTheme` maps the semantic tier onto AntD seed tokens; `deriveEChartsTheme`
  reads the structural + series tokens **in JS** (canvas can't read CSS vars) and assembles an ECharts
  theme object re-applied on theme switch.

### Tier 1 — semantic anchors (canonical `--sc-*` names + values)

| Token | Role | Light | Dark | AntD seed |
|-------|------|-------|------|-----------|
| `--sc-color-primary` | brand / primary actions | `#1677ff` | `#1668dc` | `colorPrimary` |
| `--sc-color-bg-base` | app canvas (lowest layer) | `#f5f5f5` | `#141414` | `colorBgBase`/`colorBgLayout` |
| `--sc-color-bg-surface` | panels, cards, table bodies | `#ffffff` | `#1f1f1f` | `colorBgContainer` |
| `--sc-color-bg-elevated` | popovers, dropdowns, modals | `#ffffff` | `#262626` | `colorBgElevated` |
| `--sc-color-border` | primary borders, control outlines | `#d9d9d9` | `#424242` | `colorBorder` |
| `--sc-color-border-subtle` | split lines, zebra, gridlines | `#f0f0f0` | `#303030` | `colorBorderSecondary` |
| `--sc-color-text` | primary text | `rgba(0,0,0,.88)` | `rgba(255,255,255,.85)` | `colorText` |
| `--sc-color-text-secondary` | labels, secondary text | `rgba(0,0,0,.65)` | `rgba(255,255,255,.65)` | `colorTextSecondary` |
| `--sc-color-text-disabled` | disabled, placeholders | `rgba(0,0,0,.25)` | `rgba(255,255,255,.30)` | `colorTextDisabled` |
| `--sc-color-success` | positive state | `#52c41a` | `#49aa19` | `colorSuccess` |
| `--sc-color-warning` | caution state | `#faad14` | `#d89614` | `colorWarning` |
| `--sc-color-error` | error / danger | `#ff4d4f` | `#dc4446` | `colorError` |
| `--sc-color-info` | neutral info | `#1677ff` | `#1668dc` | `colorInfo` |
| `--sc-color-selected` | selection / active tint | `#e6f4ff` | `#111a2c` | (derived) |
| `--sc-color-overlay` | modal scrim, drag overlay | `rgba(0,0,0,.45)` | `rgba(0,0,0,.65)` | (derived) |

Light `bg-surface` and `bg-elevated` are both white on purpose: in light mode layer separation comes
from **shadow**; in dark mode from **lightening** (`#1f1f1f` → `#262626`).

### Tier 2 — component tokens (default alias)

The full per-surface tables live in
[theme-engine.md](../components/frontend/theme-engine.md) and the metadata schema
([07-metadata-schema.md](../system/07-metadata-schema.md)); the shape is, e.g.:

```
--sc-table-header-bg     → var(--sc-color-bg-base)
--sc-table-row-stripe-bg → var(--sc-color-border-subtle)
--sc-table-row-hover-bg  → var(--sc-color-selected)
--sc-dock-tabbar-bg      → var(--sc-color-bg-base)
--sc-dock-active-outline → var(--sc-color-primary)
--sc-form-input-bg       → var(--sc-color-bg-surface)
--sc-form-error-border   → var(--sc-color-error)
--sc-chart-axis-line     → var(--sc-color-border)
--sc-chart-gridline      → var(--sc-color-border-subtle)
--sc-chart-tooltip-bg    → var(--sc-color-bg-elevated)
--sc-up / --sc-down      → var(--sc-color-success) / var(--sc-color-error)   (retained domain tokens)
```

### Chart categorical series ramp

`--sc-ref-series-1..10`, light → dark: `#1677ff→#4096ff`, `#52c41a→#73d13d`, `#faad14→#ffc53d`,
`#ff4d4f→#ff7875`, `#722ed1→#9254de`, `#13c2c2→#36cfc9`, `#eb2f96→#f759ab`, `#fa8c16→#ffa940`,
`#2f54eb→#597ef7`, `#a0d911→#bae637`.

## Alternatives considered

- **Keep seeds as the editable layer (ADR-0017 as shipped).** Rejected: reskinning is naturally
  expressed as semantic anchors; seed/ramp tuning is advanced. (Retained as optional Tier 0.)
- **Drop seed/ramp generation entirely.** Rejected: the OKLCH generator (M6.31) is useful for brand
  reskins that want a generated ramp; keeping it optional costs nothing.
- **Un-prefixed `--color-*` / `--table-*` names (as in the source proposal).** Rejected: the metadata
  schema (doc 07), the engine's `var(--sc-…)` resolver, and every user theme already persisted in the
  `ThemeRepository` are `--sc-*`-keyed; un-prefixing is a breaking migration for no functional gain.
  The proposal's token set, values, and aliasing are adopted exactly, namespaced.
- **Keep the current cool-grey custom palette, only add tokens.** Rejected: AntD-v5-aligned values
  make the `ConfigProvider` bridge near-1:1 and are a better neutral default; the demo confirmed the
  custom palette read poorly. (A bespoke brand palette remains expressible as an app/user theme.)
- **Style ECharts from CSS variables.** Rejected: ECharts renders to `<canvas>` and cannot read CSS
  `var()` by cascade — tokens must be read in JS and assembled into a theme object (the existing
  `deriveEChartsTheme` approach), re-applied on switch.

## Consequences

**Positive**: a real, AntD-aligned, fully-switchable palette covering tables/charts/forms/dock; dark
mode works everywhere because components consume tokens; reskinning is editing ~15 anchors; the AntD
bridge is near-lossless; the chart series ramp is purpose-built and readable on both backgrounds.

**Negative / cost**: the built-in light/dark **values change** (the app's default look becomes
AntD-standard); the semantic vocabulary is **renamed/expanded** (`--sc-color-bg`→`--sc-color-bg-base`,
`--sc-color-surface`→`--sc-color-bg-surface`, `--sc-color-text-muted` splits into
`secondary`/`disabled`, `--sc-sev-*`→`--sc-color-{info,success,warning,error}`,
`--sc-color-positive`/`negative`→`success`/`error`), so component CSS, built-in themes, the
AntD/ECharts bridges, and the doc-07 schema must migrate; the M6.31 user-theme editor **pivots** from
seed-editing to semantic-anchor editing (seeds become an optional advanced panel).

**Stored-theme migration (expand/contract, ADR-0015).** User themes already persisted in the
`ThemeRepository` (M6.31) reference the OLD `--sc-color-*` keys. The rename is handled **expand-first**:
the engine carries a **read-time alias map** (old key → new key, e.g. `--sc-color-bg`→`--sc-color-bg-base`,
`--sc-color-text-muted`→`--sc-color-text-secondary`, `--sc-sev-error`→`--sc-color-error`) applied when
a stored/app theme document is loaded, so old documents keep resolving — the change is **additive, not
breaking**, under ADR-0015. The alias map is dropped (contract) no earlier than the next release. The
metadata `themes` schema gains the new token names additively (old names still accepted via the alias);
a theme that references a token neither known nor aliased falls back to the built-in default for that
axis (theme-engine.md failure mode), never an error. (Stored themes also keep their old *values*, which
is fine — they're literal colors, mode-correct as saved.)

**Follow-up obligations** (the implementation slices, each its own MR):
1. Token vocabulary + built-in light/dark themes (the Tier-1 anchors + Tier-2 aliases + series ramp)
   in `@soliscode/theme`; keep `--sc-up`/`--sc-down`/flash domain tokens.
2. Convert all framework component CSS (grid, chrome, table-view, charts) to consume the tokens —
   fixing dark mode (#57).
3. Expand `deriveAntdTheme` (semantic→AntD seeds) and `deriveEChartsTheme` (structure + 10-series).
4. Pivot the user-theme editor to edit the semantic anchors; keep seed→ramp as an optional path.
5. Update [theme-engine.md](../components/frontend/theme-engine.md),
   [07-metadata-schema.md](../system/07-metadata-schema.md) §themes, and
   [themes.md](../features/themes.md); add the WCAG-AA contrast lint on the new text/bg pairs.
6. E2e: dark mode covers the column-menu/search/filter; the chart re-themes on switch.

On acceptance, set this ADR to **Accepted**, mark ADR-0017 *Accepted (refined by ADR-0020)*, and add
the row to the [executive-summary decision table](../system/01-executive-summary.md).
