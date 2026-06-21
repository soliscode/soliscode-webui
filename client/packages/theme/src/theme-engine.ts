/**
 * ThemeEngine (theme-engine.md): holds the active `(color, density)` selection, registers built-in +
 * app themes, resolves the token graph, applies the **raw merged map** (var() chains) to every
 * registered `:root` sink so the browser cascades DOM styling, and exposes the **concrete resolved**
 * map for the AntD/ECharts bridges. Switching a theme is a variable rewrite + an `onChange` emit —
 * no data-plane or React involvement (R2/L3).
 *
 * Dependency-free and host-agnostic: `applyTo` takes a {@link StyleTarget} (the app shell passes
 * `window.document.documentElement.style`). User-theme authoring (`createTheme`/`saveTheme`/…) is
 * M6.31 and not implemented here.
 */
import {
  BUILTIN_THEMES,
  DEFAULT_COLOR_DARK,
  DEFAULT_COLOR_LIGHT,
  DEFAULT_DENSITY,
  DENSITY_NORMAL,
  THEME_LIGHT,
} from './built-in-themes.js';
import { flattenTokens, mergeTokens } from './resolve.js';
import type {
  ColorThemeDefinition,
  DensityThemeDefinition,
  ThemeDefinition,
  TokenMap,
} from './tokens.js';

/** A minimal `:root` style sink — `document.documentElement.style` (a CSSStyleDeclaration) satisfies it. */
export interface StyleTarget {
  setProperty(property: string, value: string): void;
}

export interface ThemeSummary {
  id: string;
  kind: 'color' | 'density';
  mode?: 'light' | 'dark';
  provenance: 'builtin' | 'app' | 'user';
}

export interface ThemeEngineOptions {
  /** App-designated default ids (doc 07 `defaultThemes`); fall back to the built-ins when absent. */
  defaultColor?: string;
  defaultDark?: string;
  defaultDensity?: string;
}

type Axis = 'color' | 'density';
type Unsubscribe = () => void;

export class ThemeEngine {
  private readonly colorThemes = new Map<string, ColorThemeDefinition>();
  private readonly densityThemes = new Map<string, DensityThemeDefinition>();
  private readonly targets = new Set<StyleTarget>();
  private readonly listeners = new Set<(axis: Axis) => void>();
  private readonly lightId: string;
  private readonly darkId: string;
  private colorId: string;
  private densityId: string;
  private merged: TokenMap = {};
  private concrete: TokenMap = {};

  constructor(opts: ThemeEngineOptions = {}) {
    // Set the active ids first so the single recompute inside registerThemes resolves real state.
    this.lightId = opts.defaultColor ?? DEFAULT_COLOR_LIGHT;
    this.darkId = opts.defaultDark ?? DEFAULT_COLOR_DARK;
    this.colorId = this.lightId;
    this.densityId = opts.defaultDensity ?? DEFAULT_DENSITY;
    this.registerThemes(BUILTIN_THEMES);
  }

  /**
   * Register built-in + Application Definition themes (idempotent; later wins by id). Re-applies to
   * registered `:root` sinks so a live re-register that changes the *active* theme's tokens (e.g. a
   * METADATA_UPDATE) repaints immediately (no-op during construction — no targets yet).
   */
  registerThemes(themes: readonly ThemeDefinition[]): void {
    for (const theme of themes) {
      if (theme.kind === 'color') {
        this.colorThemes.set(theme.id, theme);
      } else {
        this.densityThemes.set(theme.id, theme);
      }
    }
    this.recompute();
    this.applyAll();
  }

  list(kind: Axis): ThemeSummary[] {
    const themes: ThemeDefinition[] =
      kind === 'color' ? [...this.colorThemes.values()] : [...this.densityThemes.values()];
    return themes.map((t) => ({
      id: t.id,
      kind: t.kind,
      mode: t.kind === 'color' ? t.mode : undefined,
      provenance: t.provenance ?? 'app',
    }));
  }

  setColorTheme(id: string): void {
    this.colorId = id;
    this.recompute();
    this.applyAll();
    this.emit('color');
  }

  setDensity(id: string): void {
    this.densityId = id;
    this.recompute();
    this.applyAll();
    this.emit('density');
  }

  current(): { color: string; density: string } {
    return { color: this.colorId, density: this.densityId };
  }

  /** The active color theme's mode (light/dark) — drives the AntD algorithm + dockview theme class. */
  mode(): 'light' | 'dark' {
    return this.colorThemes.get(this.colorId)?.mode ?? 'light';
  }

  /** App-designated default light/dark ids, for OS `prefers-color-scheme` sync (T14). */
  osSyncPair(): { light: string; dark: string } {
    return { light: this.lightId, dark: this.darkId };
  }

  /** The concrete resolved token map (var() flattened) — for the AntD/ECharts bridges. */
  tokens(): Readonly<TokenMap> {
    return this.concrete;
  }

  /** The raw merged map (var() chains preserved) — what gets written to `:root`. */
  cssVariables(): Readonly<TokenMap> {
    return this.merged;
  }

  /** Register a `:root` sink and write the current variables to it (per-window application). */
  applyTo(target: StyleTarget): Unsubscribe {
    this.targets.add(target);
    this.write(target);
    return () => this.targets.delete(target);
  }

  onChange(cb: (axis: Axis) => void): Unsubscribe {
    this.listeners.add(cb);
    return () => this.listeners.delete(cb);
  }

  private recompute(): void {
    const color =
      this.colorThemes.get(this.colorId) ?? this.colorThemes.get(this.lightId) ?? THEME_LIGHT;
    const density =
      this.densityThemes.get(this.densityId) ??
      this.densityThemes.get(DEFAULT_DENSITY) ??
      DENSITY_NORMAL;
    this.merged = mergeTokens(color, density);
    this.concrete = flattenTokens(this.merged);
  }

  // NOTE: writes the current keys but does not remove keys absent from the new theme. Harmless while
  // all built-ins share one key set; revisit when M6.31 app/user themes add bespoke `--sc-*` keys
  // (track the applied key set per target and clear the difference on switch).
  private write(target: StyleTarget): void {
    for (const [name, value] of Object.entries(this.merged)) {
      target.setProperty(name, value);
    }
  }

  private applyAll(): void {
    for (const target of this.targets) {
      this.write(target);
    }
  }

  private emit(axis: Axis): void {
    for (const cb of this.listeners) {
      cb(axis);
    }
  }
}
