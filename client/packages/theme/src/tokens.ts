/**
 * The two-tier-editable color token model + density tokens (ADR-0020, refining ADR-0017;
 * docs/design/components/frontend/theme-engine.md). A color theme overlays only the tokens it changes
 * onto a built-in base of its mode. The editable layer is **Tier 1** (semantic anchors,
 * `--sc-color-*`); **Tier 2** component tokens default to a Tier-1 anchor via `var()`
 * (`--sc-grid-up: var(--sc-up)`, `--sc-up: var(--sc-color-success)`), so the browser resolves DOM
 * styling with no JS recompute. The engine additionally flattens the reference graph to a concrete
 * map for JS consumers (AntD/ECharts) — see {@link ./resolve}.
 *
 * Built-in themes set anchors as **literal** values (no seeds). The optional Tier-0 seed→ramp path
 * (`generateRamp`, oklch.ts) is for user themes; the categorical chart series lives in `tokens.series`.
 */

/** A CSS custom property name in the framework namespace. */
export type ScVar = `--sc-${string}`;

/** Provenance + identity shared by color and density theme definitions (doc 07 "themes"). */
export interface ThemeBase {
  id: string;
  /** Human-readable display name; user themes carry the author's name (the picker shows it, falling
   * back to an id-derived label when absent, as built-in/app themes do). */
  name?: string;
  /** Where the theme came from; built-in/app are read-only, user themes are owner-editable (M6.31). */
  provenance?: 'builtin' | 'app' | 'user';
  /** User themes are keyed by (owner, appId) so one app's themes don't leak into another (M6.31). */
  owner?: string;
  appId?: string;
}

/** Tier-1 reference tokens: seed colors (→ generated ramps) + an optional curated series palette. */
export interface RefTokens {
  /** Named seed colors (e.g. `neutral`, `brand`); each seeds a `--sc-ref-<seed>-<step>` ramp. */
  seeds: Record<string, string>;
  /**
   * Concrete `--sc-ref-*` step values: overrides of generated steps, or — for built-in themes — the
   * full hand-authored ramps (built-ins carry no seeds-only reskin; they ship concrete).
   */
  ramps?: Record<ScVar, string>;
  /** The curated categorical data-viz palette → `--sc-ref-series-1..N`. */
  series?: string[];
}

/** Tier-2 semantic tokens (`--sc-color-*`, `--sc-up`/`--sc-down`, severity, flash). */
export type SemanticTokens = Record<ScVar, string>;

/** Tier-3 component tokens (`--sc-grid-*`, `--sc-chart-*`), defaulting from semantic tokens. */
export type ComponentTokens = Record<ScVar, string>;

/** A single-mode color theme (ADR-0020/ADR-0017: a light theme and a dark theme are two entries). */
export interface ColorThemeDefinition extends ThemeBase {
  kind: 'color';
  mode: 'light' | 'dark';
  tokens: {
    /** Tier 0 — optional seeds for generated tonal ramps (the advanced path); usually absent. */
    ref?: RefTokens;
    /** Tier 1 — the editable semantic anchors, carrying the mode's values. */
    semantic?: SemanticTokens;
    /** Tier 2 — component tokens, each aliasing a Tier-1 anchor by default. */
    component?: ComponentTokens;
    /** Categorical chart series palette → `--sc-ref-series-1..N` (its own ramp; ADR-0020). */
    series?: string[];
  };
}

/** A density theme: a flat map (row height, padding, font sizes, control heights). No mode. */
export interface DensityThemeDefinition extends ThemeBase {
  kind: 'density';
  tokens: Record<ScVar, string>;
}

export type ThemeDefinition = ColorThemeDefinition | DensityThemeDefinition;

/** The flattened, concrete token map applied to `:root` and consumed by the JS bridges. */
export type TokenMap = Record<ScVar, string>;
