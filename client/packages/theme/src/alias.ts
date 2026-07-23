import type { ColorThemeDefinition, ScVar } from './tokens.js';

/**
 * Backward-compatibility aliases from the pre-ADR-0020 semantic token names to the new anchors
 * (ADR-0020 "Stored-theme migration", expand/contract per ADR-0015). Applied at theme load so app/user
 * themes saved against the old vocabulary keep resolving onto the new built-in base; the new bridges +
 * component CSS read only the new names. Drop this map a release after the contract step.
 */
export const TOKEN_ALIASES: Readonly<Record<string, ScVar>> = {
  '--sc-color-bg': '--sc-color-bg-base',
  '--sc-color-surface': '--sc-color-bg-surface',
  '--sc-color-text-muted': '--sc-color-text-secondary',
  '--sc-color-positive': '--sc-color-success',
  '--sc-color-negative': '--sc-color-error',
  '--sc-sev-info': '--sc-color-info',
  '--sc-sev-success': '--sc-color-success',
  '--sc-sev-warning': '--sc-color-warning',
  '--sc-sev-error': '--sc-color-error',
};

/** Rewrite any `var(--old)` references in a token value to their new anchor names. */
function aliasValue(value: string): string {
  return value.replace(
    /var\((--sc-[a-z0-9-]+)\)/g,
    (_match: string, ref: string) => `var(${TOKEN_ALIASES[ref] ?? ref})`
  );
}

/** Rewrite a token map's old keys → new anchors and old `var()` refs in its values. */
function aliasMap(
  map: Readonly<Record<ScVar, string>> | undefined
): Record<ScVar, string> | undefined {
  if (!map) {
    return map;
  }
  const out: Record<ScVar, string> = {};
  for (const [key, value] of Object.entries(map)) {
    out[TOKEN_ALIASES[key] ?? (key as ScVar)] = aliasValue(value);
  }
  return out;
}

/**
 * Return a color theme with pre-ADR-0020 token names migrated to the new anchors. A no-op for themes
 * already on the new vocabulary (built-ins), so it is safe to apply to every registered theme.
 */
export function aliasColorTheme(theme: ColorThemeDefinition): ColorThemeDefinition {
  return {
    ...theme,
    tokens: {
      ...theme.tokens,
      semantic: aliasMap(theme.tokens.semantic),
      component: aliasMap(theme.tokens.component),
    },
  };
}
