/**
 * The built-in theme base sets that ship with the package (ADR-0020, refining ADR-0017; theme-engine.md):
 * a light and a dark color theme + three density themes. The color model is **two-tier-editable**:
 *
 * - **Tier 1 — semantic anchors** (`--sc-color-*`): ~15 AntD-v5-aligned tokens carrying the mode's
 *   literal light/dark values. This is the editable layer.
 * - **Tier 2 — component tokens** (`--sc-table-*`/`--sc-dock-*`/`--sc-form-*`/`--sc-chart-*` + the
 *   retained finance domain tokens `--sc-up`/`--sc-down`/`--sc-flash-*`/`--sc-grid-*`): each defaults
 *   to (aliases) a Tier-1 anchor via `var()`, so overriding an anchor cascades natively.
 * - **Categorical series** (`tokens.series`): the chart palette, its own ramp (not an alias).
 *
 * Built-ins set anchors as literal values (no seeds): Tier-0 seed→ramp generation is the optional
 * advanced path for user themes (oklch.ts), not used here. App/user themes overlay only what they change.
 */
import type {
  ColorThemeDefinition,
  DensityThemeDefinition,
  ScVar,
  ThemeDefinition,
} from './tokens.js';

/** Tier 1 — the ~15 semantic anchors, light values (AntD v5 defaults). */
const LIGHT_ANCHORS: Record<ScVar, string> = {
  '--sc-color-primary': '#1677ff',
  '--sc-color-bg-base': '#f5f5f5',
  '--sc-color-bg-surface': '#ffffff',
  '--sc-color-bg-elevated': '#ffffff',
  '--sc-color-border': '#d9d9d9',
  '--sc-color-border-strong': '#bfbfbf',
  '--sc-color-border-subtle': '#f0f0f0',
  '--sc-color-text': 'rgba(0, 0, 0, 0.88)',
  '--sc-color-text-secondary': 'rgba(0, 0, 0, 0.65)',
  '--sc-color-text-disabled': 'rgba(0, 0, 0, 0.25)',
  '--sc-color-success': '#52c41a',
  '--sc-color-warning': '#faad14',
  '--sc-color-error': '#ff4d4f',
  '--sc-color-info': '#1677ff',
  '--sc-color-selected': '#e6f4ff',
  '--sc-color-overlay': 'rgba(0, 0, 0, 0.45)',
};

/** Tier 1 — the ~15 semantic anchors, dark values (AntD v5 defaults). */
const DARK_ANCHORS: Record<ScVar, string> = {
  '--sc-color-primary': '#1668dc',
  '--sc-color-bg-base': '#141414',
  '--sc-color-bg-surface': '#1f1f1f',
  '--sc-color-bg-elevated': '#262626',
  '--sc-color-border': '#424242',
  '--sc-color-border-strong': '#5f5f5f',
  '--sc-color-border-subtle': '#303030',
  '--sc-color-text': 'rgba(255, 255, 255, 0.85)',
  '--sc-color-text-secondary': 'rgba(255, 255, 255, 0.65)',
  '--sc-color-text-disabled': 'rgba(255, 255, 255, 0.30)',
  '--sc-color-success': '#49aa19',
  '--sc-color-warning': '#d89614',
  '--sc-color-error': '#dc4446',
  '--sc-color-info': '#1668dc',
  '--sc-color-selected': '#111a2c',
  '--sc-color-overlay': 'rgba(0, 0, 0, 0.65)',
};

/** Tier 2 — component tokens (mode-agnostic; each aliases a Tier-1 anchor via var()). */
const COMPONENT: Record<ScVar, string> = {
  // Tables
  '--sc-table-header-bg': 'var(--sc-color-bg-base)',
  '--sc-table-header-text': 'var(--sc-color-text-secondary)',
  '--sc-table-row-bg': 'var(--sc-color-bg-surface)',
  '--sc-table-row-stripe-bg': 'var(--sc-color-border-subtle)',
  '--sc-table-row-hover-bg': 'var(--sc-color-selected)',
  '--sc-table-row-selected-bg': 'var(--sc-color-selected)',
  '--sc-table-cell-border': 'var(--sc-color-border-subtle)',
  '--sc-table-sticky-shadow': 'var(--sc-color-overlay)',
  // Dockview (the panel/tab chrome binds its --dv-* to these)
  '--sc-dock-group-bg': 'var(--sc-color-bg-surface)',
  '--sc-dock-tabbar-bg': 'var(--sc-color-bg-base)',
  '--sc-dock-tab-active-bg': 'var(--sc-color-bg-surface)',
  '--sc-dock-tab-inactive-bg': 'var(--sc-color-bg-base)',
  '--sc-dock-tab-text': 'var(--sc-color-text-secondary)',
  '--sc-dock-tab-text-active': 'var(--sc-color-text)',
  '--sc-dock-sash': 'var(--sc-color-border-strong)',
  '--sc-dock-active-outline': 'var(--sc-color-primary)',
  '--sc-dock-dragover-bg': 'var(--sc-color-selected)',
  // Forms
  '--sc-form-label-text': 'var(--sc-color-text-secondary)',
  '--sc-form-input-bg': 'var(--sc-color-bg-surface)',
  '--sc-form-input-text': 'var(--sc-color-text)',
  '--sc-form-placeholder': 'var(--sc-color-text-disabled)',
  '--sc-form-input-border': 'var(--sc-color-border)',
  '--sc-form-input-border-hover': 'var(--sc-color-primary)',
  '--sc-form-input-border-focus': 'var(--sc-color-primary)',
  '--sc-form-disabled-bg': 'var(--sc-color-bg-base)',
  '--sc-form-error-border': 'var(--sc-color-error)',
  '--sc-form-error-text': 'var(--sc-color-error)',
  '--sc-form-warning-border': 'var(--sc-color-warning)',
  '--sc-form-success-border': 'var(--sc-color-success)',
  // Charts (structure; series come from tokens.series)
  '--sc-chart-axis-line': 'var(--sc-color-border)',
  '--sc-chart-axis-label': 'var(--sc-color-text-secondary)',
  '--sc-chart-gridline': 'var(--sc-color-border-subtle)',
  '--sc-chart-tooltip-bg': 'var(--sc-color-bg-elevated)',
  '--sc-chart-tooltip-text': 'var(--sc-color-text)',
  '--sc-chart-crosshair': 'var(--sc-color-text-disabled)',
  '--sc-chart-positive': 'var(--sc-color-success)',
  '--sc-chart-negative': 'var(--sc-color-error)',
  // Finance domain (retained, ADR-0020): price direction + tick flash + grid + legacy chart up/down.
  '--sc-up': 'var(--sc-color-success)',
  '--sc-down': 'var(--sc-color-error)',
  '--sc-flash-up': 'var(--sc-color-success)',
  '--sc-flash-down': 'var(--sc-color-error)',
  '--sc-grid-bg': 'var(--sc-color-bg-surface)',
  '--sc-grid-border': 'var(--sc-color-border-subtle)',
  '--sc-grid-header-bg': 'var(--sc-table-header-bg)',
  '--sc-grid-up': 'var(--sc-up)',
  '--sc-grid-down': 'var(--sc-down)',
  '--sc-chart-up': 'var(--sc-up)',
  '--sc-chart-down': 'var(--sc-down)',
};

/** Categorical chart series — its own ramp (not an alias of the neutrals); brightened for dark. */
const SERIES_LIGHT = [
  '#1677ff',
  '#52c41a',
  '#faad14',
  '#ff4d4f',
  '#722ed1',
  '#13c2c2',
  '#eb2f96',
  '#fa8c16',
  '#2f54eb',
  '#a0d911',
];
const SERIES_DARK = [
  '#4096ff',
  '#73d13d',
  '#ffc53d',
  '#ff7875',
  '#9254de',
  '#36cfc9',
  '#f759ab',
  '#ffa940',
  '#597ef7',
  '#bae637',
];

function colorTheme(
  id: string,
  mode: 'light' | 'dark',
  anchors: Record<ScVar, string>,
  series: string[]
): ColorThemeDefinition {
  return {
    id,
    kind: 'color',
    mode,
    provenance: 'builtin',
    tokens: { semantic: anchors, component: COMPONENT, series },
  };
}

function densityTheme(
  id: string,
  rowHeight: string,
  pad: string,
  fontSize: string,
  control: string,
  dock: { tabbarHeight: string; tabPadX: string; tabGap: string }
): DensityThemeDefinition {
  return {
    id,
    kind: 'density',
    provenance: 'builtin',
    tokens: {
      '--sc-row-height': rowHeight,
      '--sc-pad': pad,
      '--sc-font-size': fontSize,
      '--sc-control-height': control,
      // Dock chrome sizing (#134). DENSITY axis, not the Tier-2 component map: a sizing token in
      // the colour map would defy the axis partition (ADR-0017: the axes share no tokens) and be
      // frozen into every saved user COLOUR theme. Literals, so there is no cross-axis var() edge.
      // The ladder's floor is the tab controls' 20px hit target + the #107 1px boundary — density
      // compresses the whitespace ABOVE that floor and never the controls themselves.
      '--sc-dock-tabbar-height': dock.tabbarHeight,
      '--sc-dock-tab-pad-x': dock.tabPadX,
      '--sc-dock-tab-gap': dock.tabGap,
    },
  };
}

export const THEME_LIGHT = colorTheme('theme.light', 'light', LIGHT_ANCHORS, SERIES_LIGHT);
export const THEME_DARK = colorTheme('theme.dark', 'dark', DARK_ANCHORS, SERIES_DARK);
const DOCK_COMPACT = { tabbarHeight: '24px', tabPadX: '2px', tabGap: '2px' };
const DOCK_NORMAL = { tabbarHeight: '28px', tabPadX: '4px', tabGap: '4px' };
const DOCK_SPACIOUS = { tabbarHeight: '32px', tabPadX: '6px', tabGap: '6px' };

export const DENSITY_COMPACT = densityTheme(
  'density.compact',
  '22px',
  '4px',
  '12px',
  '24px',
  DOCK_COMPACT
);
export const DENSITY_NORMAL = densityTheme(
  'density.normal',
  '28px',
  '8px',
  '13px',
  '32px',
  DOCK_NORMAL
);
export const DENSITY_SPACIOUS = densityTheme(
  'density.spacious',
  '34px',
  '12px',
  '14px',
  '40px',
  DOCK_SPACIOUS
);

/** All built-in themes (both axes). The engine registers these before app/user themes. */
export const BUILTIN_THEMES: ThemeDefinition[] = [
  THEME_LIGHT,
  THEME_DARK,
  DENSITY_COMPACT,
  DENSITY_NORMAL,
  DENSITY_SPACIOUS,
];

/** The package's fallback selection when the app/metadata names none (theme-engine.md failure modes). */
export const DEFAULT_COLOR_LIGHT = THEME_LIGHT.id;
export const DEFAULT_COLOR_DARK = THEME_DARK.id;
export const DEFAULT_DENSITY = DENSITY_NORMAL.id;
