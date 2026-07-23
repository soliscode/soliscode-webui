/**
 * A per-device fast-path cache of the user's theme + density selection (#89). The DURABLE, cross-window
 * source of truth is the global `theme.color` / `theme.density` setting (persisted over the connection);
 * this localStorage mirror exists ONLY to apply the last-known selection at boot BEFORE the async settings
 * load resolves, so the shell paints the user's theme immediately instead of flashing the app default and
 * then swapping. The server value WINS once it loads (the shell writes it back through here), so a stale
 * cache is self-correcting; a cross-device difference resolves to the server value on load.
 *
 * Every access is guarded: `localStorage` throws in private-mode / storage-disabled browsers, and a failure
 * must degrade to "no fast-path" (the app defaults + the server setting), never break boot.
 */
const KEY = { color: 'sc.theme.color', density: 'sc.theme.density' } as const;

export interface ThemePreference {
  color?: string;
  density?: string;
}

/** The cached selection (both axes optional), or `{}` when storage is unavailable / empty. */
export function readThemePreference(): ThemePreference {
  try {
    return {
      color: localStorage.getItem(KEY.color) ?? undefined,
      density: localStorage.getItem(KEY.density) ?? undefined,
    };
  } catch {
    return {};
  }
}

/** Mirror one axis's effective value into the cache (best-effort; a failure just means no fast-path). */
export function writeThemePreference(axis: 'color' | 'density', value: string): void {
  try {
    localStorage.setItem(KEY[axis], value);
  } catch {
    // storage unavailable — the server setting still persists the selection; skip the fast-path
  }
}
