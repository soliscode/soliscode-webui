/**
 * The built-in theme base sets that ship with the package (theme-engine.md §Three-tier tokens):
 * a light and a dark color theme that share mode-agnostic tier-1 ramps and differ only in their
 * tier-2 **semantic remap** ("semantic remap over shared ramps"), plus three density themes. App
 * and user themes overlay only the tokens they change onto the base of their mode/axis.
 *
 * Ramps are concrete (ADR-0017: built-ins ship hand-authored steps — no runtime ramp generation).
 * Semantic and component tokens are expressed as `var()` references so overriding any tier cascades
 * to lower tiers natively; the engine flattens them to concrete values for the AntD/ECharts bridges.
 */
import type {
  ColorThemeDefinition,
  DensityThemeDefinition,
  ScVar,
  ThemeDefinition,
} from './tokens.js';

/** Shared tier-1 ramps (mode-agnostic): a cool-neutral greyscale + brand/positive/negative steps. */
const REF_RAMPS: Record<ScVar, string> = {
  '--sc-ref-neutral-50': '#f7f9fb',
  '--sc-ref-neutral-100': '#eef1f5',
  '--sc-ref-neutral-200': '#dde3ea',
  '--sc-ref-neutral-300': '#c3ccd6',
  '--sc-ref-neutral-400': '#9aa6b2',
  '--sc-ref-neutral-500': '#6b7785',
  '--sc-ref-neutral-600': '#4d5763',
  '--sc-ref-neutral-700': '#3a424c',
  '--sc-ref-neutral-800': '#272d35',
  '--sc-ref-neutral-900': '#171b21',
  '--sc-ref-neutral-950': '#0f1318',
  '--sc-ref-brand-400': '#60a5fa',
  '--sc-ref-brand-500': '#3b82f6',
  '--sc-ref-brand-600': '#2563eb',
  '--sc-ref-brand-700': '#1d4ed8',
  '--sc-ref-positive-400': '#34d399',
  '--sc-ref-positive-500': '#26c281',
  '--sc-ref-positive-600': '#1ea672',
  '--sc-ref-negative-400': '#f87171',
  '--sc-ref-negative-500': '#e8504f',
  '--sc-ref-negative-600': '#dc2626',
  '--sc-ref-amber-500': '#e8a33d',
};

/** Curated categorical data-viz palette → `--sc-ref-series-1..N` (charts T15). */
const SERIES = ['#3b82f6', '#26c281', '#e8a33d', '#a855f7', '#ec4899', '#14b8a6'];

const SEEDS = { neutral: '#6b7785', brand: '#3b82f6', positive: '#26c281', negative: '#e8504f' };

/** Tier-3 component tokens — identical across modes (they reference the remapped semantic tier). */
const COMPONENT: Record<ScVar, string> = {
  '--sc-grid-bg': 'var(--sc-color-bg)',
  '--sc-grid-border': 'var(--sc-color-border)',
  '--sc-grid-up': 'var(--sc-up)',
  '--sc-grid-down': 'var(--sc-down)',
  '--sc-chart-axis': 'var(--sc-color-text-muted)',
  '--sc-chart-grid': 'var(--sc-color-border)',
  '--sc-chart-up': 'var(--sc-up)',
  '--sc-chart-down': 'var(--sc-down)',
};

const LIGHT_SEMANTIC: Record<ScVar, string> = {
  '--sc-color-bg': 'var(--sc-ref-neutral-50)',
  '--sc-color-surface': 'var(--sc-ref-neutral-100)',
  '--sc-color-text': 'var(--sc-ref-neutral-900)',
  '--sc-color-text-muted': 'var(--sc-ref-neutral-600)',
  '--sc-color-border': 'var(--sc-ref-neutral-200)',
  '--sc-color-primary': 'var(--sc-ref-brand-600)',
  '--sc-color-positive': 'var(--sc-ref-positive-600)',
  '--sc-color-negative': 'var(--sc-ref-negative-600)',
  '--sc-up': 'var(--sc-color-positive)',
  '--sc-down': 'var(--sc-color-negative)',
  '--sc-sev-info': 'var(--sc-ref-brand-500)',
  '--sc-sev-success': 'var(--sc-ref-positive-500)',
  '--sc-sev-warning': 'var(--sc-ref-amber-500)',
  '--sc-sev-error': 'var(--sc-ref-negative-500)',
  '--sc-flash-up': 'var(--sc-ref-positive-400)',
  '--sc-flash-down': 'var(--sc-ref-negative-400)',
};

const DARK_SEMANTIC: Record<ScVar, string> = {
  '--sc-color-bg': 'var(--sc-ref-neutral-950)',
  '--sc-color-surface': 'var(--sc-ref-neutral-900)',
  '--sc-color-text': 'var(--sc-ref-neutral-50)',
  '--sc-color-text-muted': 'var(--sc-ref-neutral-400)',
  '--sc-color-border': 'var(--sc-ref-neutral-800)',
  '--sc-color-primary': 'var(--sc-ref-brand-500)',
  '--sc-color-positive': 'var(--sc-ref-positive-500)',
  '--sc-color-negative': 'var(--sc-ref-negative-500)',
  '--sc-up': 'var(--sc-color-positive)',
  '--sc-down': 'var(--sc-color-negative)',
  '--sc-sev-info': 'var(--sc-ref-brand-400)',
  '--sc-sev-success': 'var(--sc-ref-positive-400)',
  '--sc-sev-warning': 'var(--sc-ref-amber-500)',
  '--sc-sev-error': 'var(--sc-ref-negative-400)',
  '--sc-flash-up': 'var(--sc-ref-positive-500)',
  '--sc-flash-down': 'var(--sc-ref-negative-500)',
};

function colorTheme(
  id: string,
  mode: 'light' | 'dark',
  semantic: Record<ScVar, string>
): ColorThemeDefinition {
  return {
    id,
    kind: 'color',
    mode,
    provenance: 'builtin',
    tokens: {
      ref: { seeds: SEEDS, ramps: REF_RAMPS, series: SERIES },
      semantic,
      component: COMPONENT,
    },
  };
}

function densityTheme(
  id: string,
  rowHeight: string,
  pad: string,
  fontSize: string,
  control: string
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
    },
  };
}

export const THEME_LIGHT = colorTheme('theme.light', 'light', LIGHT_SEMANTIC);
export const THEME_DARK = colorTheme('theme.dark', 'dark', DARK_SEMANTIC);
export const DENSITY_COMPACT = densityTheme('density.compact', '22px', '4px', '12px', '24px');
export const DENSITY_NORMAL = densityTheme('density.normal', '28px', '8px', '13px', '32px');
export const DENSITY_SPACIOUS = densityTheme('density.spacious', '34px', '12px', '14px', '40px');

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
