/**
 * Token resolution (theme-engine.md §Concrete values for JS consumers). Two representations:
 *
 * - {@link mergeTokens} — the **raw merged map** (built-in base of the theme's mode ⊕ the theme's
 *   overlay ⊕ density), with `var()` reference chains preserved. A theme overlays only the tokens it
 *   changes onto the base of its mode (so a partial app/user theme still has every token). This is
 *   what gets written to `:root`, so the browser cascades DOM styling with no JS recompute.
 * - {@link flattenTokens} — the same map with every `var(--sc-…)` reference **flattened** to its
 *   concrete value via a memoized depth-first walk (cycles rejected). This is what `tokens()` returns
 *   and the AntD/ECharts bridges + contrast lint consume (they can't read `var()`).
 */
import { DENSITY_NORMAL, THEME_DARK, THEME_LIGHT } from './built-in-themes.js';
import type { ColorThemeDefinition, DensityThemeDefinition, TokenMap } from './tokens.js';

/** Overlay a color theme's tiers onto an accumulator (optional ramps → series → semantic → component). */
function applyColorTiers(out: TokenMap, theme: ColorThemeDefinition): void {
  const ref = theme.tokens.ref;
  if (ref?.ramps) {
    Object.assign(out, ref.ramps);
  }
  // Series is a top-level `tokens.series` (ADR-0020); `ref.series` is the legacy fallback.
  (theme.tokens.series ?? ref?.series ?? []).forEach((value, i) => {
    out[`--sc-ref-series-${String(i + 1)}`] = value;
  });
  if (theme.tokens.semantic) {
    Object.assign(out, theme.tokens.semantic);
  }
  if (theme.tokens.component) {
    Object.assign(out, theme.tokens.component);
  }
}

/** Merge a (color, density) selection into the raw token map (base ⊕ overlay; var() chains intact). */
export function mergeTokens(
  color: ColorThemeDefinition,
  density: DensityThemeDefinition
): TokenMap {
  const out: TokenMap = {};
  // Built-in base of the theme's mode first, then the theme's own overlay.
  applyColorTiers(out, color.mode === 'dark' ? THEME_DARK : THEME_LIGHT);
  applyColorTiers(out, color);
  // Density: the normal built-in base, then the selected density overlay.
  Object.assign(out, DENSITY_NORMAL.tokens, density.tokens);
  return out;
}

/**
 * Flatten `var(--sc-…)` references to concrete values. Resolution is a memoized depth-first walk of
 * the reference graph; a reference cycle throws (rejected at theme publish/save validation). A
 * dangling reference resolves to the empty string (missing tokens are impossible after the built-in
 * base merge; malformed metadata is caught at publish time).
 */
export function flattenTokens(raw: Readonly<TokenMap>): TokenMap {
  const src = raw as Readonly<Record<string, string>>;
  const out: Record<string, string> = {};
  const inProgress = new Set<string>();

  const resolveName = (name: string): string => {
    const cached = out[name];
    if (cached !== undefined) {
      return cached;
    }
    if (inProgress.has(name)) {
      throw new Error(`cycle in token references at ${name}`);
    }
    const rawValue = src[name];
    if (rawValue === undefined) {
      return '';
    }
    inProgress.add(name);
    // Fresh regex literal per call — a shared global regex would corrupt lastIndex across the
    // recursive resolveName() invocations the callback triggers.
    const resolved = rawValue.replace(/var\((--sc-[a-z0-9-]+)\)/g, (_match: string, ref: string) =>
      resolveName(ref)
    );
    inProgress.delete(name);
    out[name] = resolved;
    return resolved;
  };

  for (const name of Object.keys(src)) {
    resolveName(name);
  }
  return out;
}

/** The concrete resolved map for a (color, density) pair — `tokens()` / bridge input. */
export function resolveTokens(
  color: ColorThemeDefinition,
  density: DensityThemeDefinition
): TokenMap {
  return flattenTokens(mergeTokens(color, density));
}
