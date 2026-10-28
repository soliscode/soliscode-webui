/**
 * ThemeEngine (theme-engine.md): holds the active `(color, density)` selection, registers built-in +
 * app themes, resolves the token graph, applies the **raw merged map** (var() chains) to every
 * registered `:root` sink so the browser cascades DOM styling, and exposes the **concrete resolved**
 * map for the AntD/ECharts bridges. Switching a theme is a variable rewrite + an `onChange` emit —
 * no data-plane or React involvement (R2/L3).
 *
 * Dependency-free and host-agnostic: `applyTo` takes a {@link StyleTarget} (the app shell passes
 * `window.document.documentElement.style`). User-theme authoring (`createTheme`/`copyTheme`/`preview`/
 * `saveTheme`/`deleteTheme`/`loadUserThemes`) persists through an injected {@link ThemeStore} port so
 * the engine itself imports no `@soliscode/connection` (the store impl + editor UI live in
 * `@soliscode/settings`).
 */
import { aliasColorTheme } from './alias.js';
import { contrastRatio, generateRamp } from './oklch.js';
import { flattenTokens, mergeTokens } from './resolve.js';
import { themeTokenError } from './token-values.js';
import { UI_FONT_FAMILY } from './ui-font.js';
import {
  BUILTIN_THEMES,
  DEFAULT_COLOR_DARK,
  DEFAULT_COLOR_LIGHT,
  DEFAULT_DENSITY,
  DENSITY_NORMAL,
  THEME_LIGHT,
} from './built-in-themes.js';
import type {
  ColorThemeDefinition,
  ComponentTokens,
  DensityThemeDefinition,
  ScVar,
  SemanticTokens,
  ThemeDefinition,
  TokenMap,
} from './tokens.js';

/** A minimal `:root` style sink — `document.documentElement.style` (a CSSStyleDeclaration) satisfies it. */
export interface StyleTarget {
  setProperty(property: string, value: string): void;
}

export interface ThemeSummary {
  id: string;
  /** Display name (user themes); absent for built-in/app themes (the picker derives a label from id). */
  name?: string;
  kind: 'color' | 'density';
  mode?: 'light' | 'dark';
  provenance: 'builtin' | 'app' | 'user';
}

/**
 * Persistence port for owner-owned color themes (theme-engine.md). Implemented in `@soliscode/settings`
 * over the connection's WS_* resource CRUD → the server `ThemeRepository`; the engine never imports the
 * connection. `put` returns the stored id; the (owner, appId) tenancy is enforced server-side.
 */
export interface ThemeStore {
  list(): Promise<ThemeDefinition[]>;
  put(theme: ThemeDefinition): Promise<string>;
  delete(id: string): Promise<void>;
}

/**
 * A user-owned color theme under edit (theme-engine.md). Per ADR-0020 the editor mutates the **semantic
 * anchors** (the ~15 `--sc-color-*` Tier-1 tokens — the editable layer); component tokens default to
 * their anchors via `var()` and aren't edited directly. Optional Tier-0 `seeds` (legacy seed-based
 * themes) regenerate `--sc-ref-*` ramps at save/preview. `mode` is fixed at create/copy time (a light
 * theme and a dark theme are separate entries, ADR-0017).
 */
export interface ThemeDraft {
  id: string;
  name: string;
  mode: 'light' | 'dark';
  /** Optional Tier-0 seed colors (legacy); each regenerates a `--sc-ref-<seed>-<step>` ramp. */
  seeds: Record<string, string>;
  /** The editable layer (ADR-0020 Tier-1): the ~15 semantic anchors (`--sc-color-*`). */
  semantic: SemanticTokens;
  /** Optional Tier-2 overrides (`--sc-table-*`/`--sc-dock-*`/`--sc-grid-*`/`--sc-chart-*`). */
  component: ComponentTokens;
}

/** A saved user theme the engine refused at load, by id, with its stored name and the reason. */
export interface UnusableTheme {
  id: string;
  name?: string;
  reason: string;
}

/** A theme dropped at registration because it could not be resolved (see {@link ThemeEngine.registerThemes}). */
export interface SkippedTheme {
  id: string;
  reason: string;
}

/**
 * A theme whose shape or token syntax is wrong, as a reason, or `undefined`. Never throws: a stored
 * user theme is unvalidated JSON (design review m1).
 */
function shapeOrSyntaxError(theme: ThemeDefinition): string | undefined {
  const raw: unknown = theme;
  if (typeof raw !== 'object' || raw === null) {
    return 'malformed theme: not an object';
  }
  const fields = raw as Record<string, unknown>;
  if (typeof fields['tokens'] !== 'object' || fields['tokens'] === null) {
    return 'malformed theme: no tokens object';
  }
  if (fields['kind'] !== 'color' && fields['kind'] !== 'density') {
    return 'malformed theme: kind is neither color nor density';
  }
  try {
    return themeTokenError(theme);
  } catch {
    return 'malformed theme';
  }
}

/**
 * The reason a color theme cannot be safely registered, or `undefined` if it resolves. Trial-flattens the
 * theme's merged map (built-in base ⊕ overlay ⊕ normal density) exactly as {@link recompute} would: a
 * token-reference cycle makes {@link flattenTokens} throw, and that message is the reason. (Unresolved
 * refs are NOT a client error — the resolver tolerates them as '' at runtime; the server rejects them at
 * publish time, #88.)
 */
function colorThemeError(theme: ColorThemeDefinition): string | undefined {
  // Names and values first: a value reaches AntD's <style> text and ECharts' HTML (#310).
  const syntax = themeTokenError(theme);
  if (syntax !== undefined) {
    return syntax;
  }
  try {
    flattenTokens(mergeTokens(theme, DENSITY_NORMAL));
    return undefined;
  } catch (e) {
    return e instanceof Error ? e.message : 'unresolvable theme';
  }
}

/**
 * The reason a density theme cannot be safely registered, or `undefined` if it resolves. Density tokens
 * are part of the flattened merged map (mergeTokens folds them in), so a cyclic density token throws just
 * like a color one — trial-flatten it against the built-in light base to catch that before committing.
 */
function densityThemeError(theme: DensityThemeDefinition): string | undefined {
  const syntax = themeTokenError(theme);
  if (syntax !== undefined) {
    return syntax;
  }
  try {
    flattenTokens(mergeTokens(THEME_LIGHT, theme));
    return undefined;
  } catch (e) {
    return e instanceof Error ? e.message : 'unresolvable theme';
  }
}

/** A draft's own fields checked against the token rule, before its seeds reach the ramp generator. */
function draftSyntaxError(draft: ThemeDraft): string | undefined {
  try {
    return themeTokenError({
      id: draft.id,
      kind: 'color',
      mode: draft.mode,
      tokens: { ref: { seeds: draft.seeds }, semantic: draft.semantic, component: draft.component },
    });
  } catch {
    return 'malformed theme';
  }
}

/** The outcome of validating a draft at save time (theme-engine.md): hard errors block; warnings don't. */
export interface ThemeValidation {
  ok: boolean;
  /** Non-blocking advisories (e.g. a semantic text/background pair below WCAG AA, doc 07 / Q5). */
  warnings: string[];
  /** Blocking problems (e.g. a reference cycle) — `saveTheme` rejects when present. */
  errors: string[];
}

export interface ThemeEngineOptions {
  /** App-designated default ids (doc 07 `defaultThemes`); fall back to the built-ins when absent. */
  defaultColor?: string;
  defaultDark?: string;
  defaultDensity?: string;
  /** Persistence for user themes; absent ⇒ authoring methods that persist throw / no-op (e.g. tests). */
  store?: ThemeStore;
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
  private readonly store?: ThemeStore;
  // A live preview overrides the active color theme in recompute/mode until cleared (a switch clears it).
  private previewColor: ColorThemeDefinition | null = null;
  // Saved user themes the engine refused at load (a cycle, or a token the #310 rule refuses). They
  // still exist in the store and count toward the user's cap, so the editor lists them for deletion.
  private unusable = new Map<string, UnusableTheme>();
  // Set when recompute() had to fall back to the built-in base because the active pair cross-cycled, so
  // mode() reports the fallback's mode (light) rather than the selected theme's — keeping the degraded
  // state visually consistent (light tokens + light algorithm), not dark chrome over light tokens (#88).
  private fellBackToBase = false;
  private draftCounter = 0;

  constructor(opts: ThemeEngineOptions = {}) {
    // Set the active ids first so the single recompute inside registerThemes resolves real state.
    this.lightId = opts.defaultColor ?? DEFAULT_COLOR_LIGHT;
    this.darkId = opts.defaultDark ?? DEFAULT_COLOR_DARK;
    this.colorId = this.lightId;
    this.densityId = opts.defaultDensity ?? DEFAULT_DENSITY;
    this.store = opts.store;
    this.registerThemes(BUILTIN_THEMES);
  }

  /**
   * Register built-in + Application Definition themes (idempotent; later wins by id). Re-applies to
   * registered `:root` sinks so a live re-register that changes the *active* theme's tokens (e.g. a
   * METADATA_UPDATE) repaints immediately (no-op during construction — no targets yet).
   *
   * **Fail-closed (#88):** an app theme carrying a token-reference cycle would throw when its merged map
   * is flattened — at construction if it's the active theme, or on a later switch to it — taking down the
   * whole shell. Registration is therefore **transactional**: each theme's merged map is trial-flattened
   * BEFORE it is committed to the map, and a cyclic one is skipped (never registered, so it also can't be
   * selected later) rather than registered-then-crashed. Density themes get the same guard — their tokens
   * are part of the flattened merged map too, so a cyclic `--sc-row-height: var(--sc-row-height)` would
   * crash recompute just as a color cycle would. The skipped themes are returned so the caller can surface
   * a diagnostic. This is defence-in-depth behind the server publish-time check (MetadataValidator) — a
   * bad theme should never publish, but a slip must not brick the client.
   */
  registerThemes(themes: readonly ThemeDefinition[]): SkippedTheme[] {
    const skipped: SkippedTheme[] = [];
    for (const theme of themes) {
      // Syntax (#310) BEFORE aliasing: a stored theme is unvalidated JSON, and aliasing calls string
      // methods on its values, so a non-string value or a missing `tokens` would throw mid-batch instead
      // of skipping the one bad theme (design review m1).
      const syntax = shapeOrSyntaxError(theme);
      if (syntax !== undefined) {
        const id: unknown = (theme as unknown as { id?: unknown } | null)?.id;
        skipped.push({ id: typeof id === 'string' ? id : '(no id)', reason: syntax });
        continue;
      }
      if (theme.kind === 'color') {
        // Migrate any pre-ADR-0020 token names to the new anchors so old app/user themes still resolve
        // (a no-op for built-ins, which are already on the new vocabulary).
        const aliased = aliasColorTheme(theme);
        const reason = colorThemeError(aliased);
        if (reason !== undefined) {
          skipped.push({ id: theme.id, reason });
          continue;
        }
        this.colorThemes.set(theme.id, aliased);
      } else {
        const reason = densityThemeError(theme);
        if (reason !== undefined) {
          skipped.push({ id: theme.id, reason });
          continue;
        }
        this.densityThemes.set(theme.id, theme);
      }
    }
    this.recompute();
    this.applyAll();
    return skipped;
  }

  list(kind: Axis): ThemeSummary[] {
    const themes: ThemeDefinition[] =
      kind === 'color' ? [...this.colorThemes.values()] : [...this.densityThemes.values()];
    return themes.map((t) => ({
      id: t.id,
      name: t.name,
      kind: t.kind,
      mode: t.kind === 'color' ? t.mode : undefined,
      provenance: t.provenance ?? 'app',
    }));
  }

  setColorTheme(id: string): void {
    this.previewColor = null; // a real selection ends any live preview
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
    if (this.fellBackToBase) {
      return 'light'; // recompute fell back to the light/normal base; report its mode, not the selection's
    }
    return (this.previewColor ?? this.colorThemes.get(this.colorId))?.mode ?? 'light';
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
      this.previewColor ??
      this.colorThemes.get(this.colorId) ??
      this.colorThemes.get(this.lightId) ??
      THEME_LIGHT;
    const density =
      this.densityThemes.get(this.densityId) ??
      this.densityThemes.get(DEFAULT_DENSITY) ??
      DENSITY_NORMAL;
    const candidate = mergeTokens(color, density);
    try {
      this.concrete = flattenTokens(candidate);
      this.merged = candidate;
      this.fellBackToBase = false;
    } catch {
      // The ACTIVE (color, density) PAIR cycles. The per-theme registration guard trial-flattens each
      // theme against the DEFAULT partner, so it can't see a CROSS-AXIS cycle — a color token and a density
      // token that reference each other only cycle once that specific pair is selected. Fall back to the
      // built-in base so the shell renders (degraded) instead of throwing at boot/switch; the server
      // rejects such pairs at publish (#88). Both maps come from a known cycle-free pair, so this can't throw.
      this.merged = mergeTokens(THEME_LIGHT, DENSITY_NORMAL);
      this.concrete = flattenTokens(this.merged);
      this.fellBackToBase = true; // keep mode() consistent with the light base we just fell back to
    }
  }

  // NOTE: writes the current keys but does not remove keys absent from the new theme. Harmless while
  // all built-ins share one key set; revisit when M6.31 app/user themes add bespoke `--sc-*` keys
  // (track the applied key set per target and clear the difference on switch).
  private write(target: StyleTarget): void {
    for (const [name, value] of Object.entries(this.merged)) {
      target.setProperty(name, value);
    }
    // The standard `color-scheme` property rides along with the tokens (#116): native scrollbars
    // and form controls follow the theme's mode instead of the browser's default light scheme.
    // mode() is already fallback-consistent (#88), and every registered target — the main window,
    // dialog windows — gets it on the same recompute/applyAll path as the tokens.
    target.setProperty('color-scheme', this.mode());
    // The UI font rides along the same way (#225), and for the same reason this is the right vehicle:
    // it is a standard property, not a token on either axis, and it has to reach every document the
    // shell renders into — the main window and each detached dialog window both register here.
    //
    // Establishing it on the document root is the whole fix for the dock chrome, the panel header and
    // the view toolbar: measured, they computed to the UA serif ONLY because nothing above them set a
    // family (`dockview.css` declares none anywhere). It is deliberately the ROOT and not `body`, so
    // any element rule still wins — which is how the grid keeps its own family when it is embedded in
    // a host that never boots this engine.
    //
    // It does NOT cover the pre-boot paint: `applyTo` runs from a passive effect, so the first frame
    // has no font from here. The shell HTML carries a literal for that frame, exactly as it already
    // carries colour literals (design gate).
    target.setProperty('font-family', UI_FONT_FAMILY);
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

  // ── User-theme authoring (color axis; owner-only). Editor UI lives in @soliscode/settings. ────────

  /** Pull the owner's saved themes via the store and register them as `provenance: 'user'`. */
  /**
   * Load the user's saved themes and register them. Returns the ones skipped (a reference cycle, or a
   * token name or value the rule refuses, #310) so the shell can say why a saved theme is missing.
   */
  async loadUserThemes(): Promise<SkippedTheme[]> {
    if (!this.store) {
      return [];
    }
    const stored = await this.store.list();
    const names = new Map(
      stored.map((t) => [t.id, typeof t.name === 'string' ? t.name : undefined] as const)
    );
    // The engine is the client authority on provenance — never trust a stored provenance/owner; every
    // theme from the user store is, by definition, an owned user theme.
    const userThemes = stored
      .filter((t): t is ColorThemeDefinition => t.kind === 'color')
      .map((t): ColorThemeDefinition => ({ ...t, provenance: 'user' }));
    const skipped = this.registerThemes(userThemes);
    this.unusable = new Map(
      skipped.map((s) => {
        const name = names.get(s.id);
        return [s.id, { id: s.id, reason: s.reason, ...(name !== undefined ? { name } : {}) }];
      })
    );
    return skipped;
  }

  /** Saved user themes refused at load, still in the store: the editor offers to delete them. */
  unusableThemes(): readonly UnusableTheme[] {
    return [...this.unusable.values()];
  }

  /** Start a new owned draft, optionally seeded from a visible theme; defaults from the active theme. */
  createTheme(seed?: ThemeDefinition): ThemeDraft {
    const base =
      seed?.kind === 'color' ? seed : (this.colorThemes.get(this.colorId) ?? THEME_LIGHT);
    return this.draftFrom(base, 'My theme');
  }

  /** Copy any visible theme (built-in/app/user) into a fresh owned, editable draft (preserves mode). */
  copyTheme(id: string): ThemeDraft {
    const src = this.colorThemes.get(id) ?? THEME_LIGHT;
    return this.draftFrom(src, src.name ? `${src.name} copy` : 'My theme');
  }

  /**
   * Live-preview a draft on `:root` without saving; a {@link setColorTheme} (or save) reverts it. A
   * draft with an invalid token name or value is not previewed (#310): the previous state stays, since
   * preview applies the draft to `:root` and the AntD/ECharts bridges just as registration would.
   * Returns whether the draft was applied.
   */
  preview(draft: ThemeDraft): boolean {
    // Checked BEFORE the draft is built: building it runs the ramp generator on the seeds (design m1).
    const definition = this.checkedDraft(draft);
    if (definition === undefined || colorThemeError(definition) !== undefined) {
      return false;
    }
    this.previewColor = definition;
    this.recompute();
    this.applyAll();
    this.emit('color');
    return true;
  }

  /**
   * Persist a draft as an owned theme: validate (a reference cycle rejects), register it live, switch
   * to it, and write it through the store. Returns the stored theme id. Throws without a configured
   * store. Contrast advisories are surfaced separately by {@link validateDraft} (non-blocking).
   */
  async saveTheme(draft: ThemeDraft): Promise<string> {
    if (!this.store) {
      throw new Error('no theme store configured');
    }
    const validation = this.validateDraft(draft);
    if (!validation.ok) {
      throw new Error(`invalid theme: ${validation.errors.join('; ')}`);
    }
    const definition = this.draftToDefinition(draft);
    // Optimistic apply with rollback (the settings pattern): register + switch live, then persist; if
    // the store rejects, undo so a failed save never leaves an un-persisted theme live + selected.
    const priorColorId = this.colorId;
    const wasRegistered = this.colorThemes.has(definition.id);
    this.previewColor = null;
    this.registerThemes([definition]);
    this.setColorTheme(definition.id);
    try {
      await this.store.put(definition);
    } catch (e) {
      if (!wasRegistered) {
        this.colorThemes.delete(definition.id);
      }
      this.setColorTheme(priorColorId);
      throw e;
    }
    return definition.id;
  }

  /** Delete an owned theme (built-in/app are read-only); falls back to the default if it was active. */
  async deleteTheme(id: string): Promise<void> {
    if (!this.store) {
      throw new Error('no theme store configured');
    }
    if (this.colorThemes.get(id)?.provenance !== 'user' && !this.unusable.has(id)) {
      throw new Error(`not an owned theme: ${id}`);
    }
    // Durable-first (NOT the optimistic-with-rollback shape saveTheme uses): a delete needs no live
    // visual feedback to apply, so awaiting the store BEFORE mutating local state eliminates the phantom
    // delete entirely — a store-rejected delete throws here with nothing removed, so the theme never
    // vanishes from the UI while still present on the server (#90). (copyTheme/preview don't touch the
    // store, so neither has this phantom.)
    await this.store.delete(id);
    // Only the registered entry if it IS the user's: an unusable save can share its id with a
    // built-in or app theme, which must stay (Codex review, !487).
    if (this.colorThemes.get(id)?.provenance === 'user') {
      this.colorThemes.delete(id);
    }
    this.unusable.delete(id);
    // Fall back when the active id no longer names a registered theme: the removed user theme, or an
    // unusable save that was selected though it never registered. A colliding built-in or app theme
    // survives, and stays selected (Codex re-reviews, !487).
    if (!this.colorThemes.has(id) && (this.colorId === id || this.previewColor?.id === id)) {
      this.previewColor = null;
      this.setColorTheme(this.lightId);
    }
  }

  /**
   * Validate a draft (theme-engine.md / doc 07): a reference cycle is a hard error; semantic
   * text/background pairs below WCAG 2.1 AA (4.5:1) are warnings (Q5) the editor surfaces but that do
   * not block a save (built-in themes are AA-verified; user themes are best-effort).
   */
  validateDraft(draft: ThemeDraft): ThemeValidation {
    // Never throws (the editor calls it while rendering, outside any error boundary: design m1). Syntax
    // is checked on the draft's own fields first, before the ramp generator sees the seeds.
    const syntax = draftSyntaxError(draft);
    if (syntax !== undefined) {
      return { ok: false, warnings: [], errors: [syntax] };
    }
    let concrete: TokenMap;
    try {
      const definition = this.draftToDefinition(draft);
      const generated = themeTokenError(definition);
      if (generated !== undefined) {
        return { ok: false, warnings: [], errors: [generated] };
      }
      concrete = flattenTokens(mergeTokens(definition, DENSITY_NORMAL));
    } catch (e) {
      return {
        ok: false,
        warnings: [],
        errors: [e instanceof Error ? e.message : 'invalid theme'],
      };
    }
    const warnings: string[] = [];
    const pairs: ReadonlyArray<readonly [ScVar, ScVar, string]> = [
      ['--sc-color-text', '--sc-color-bg-base', 'body text on background'],
      ['--sc-color-text-secondary', '--sc-color-bg-base', 'muted text on background'],
      ['--sc-color-text', '--sc-color-bg-surface', 'text on surface'],
    ];
    for (const [fg, bg, label] of pairs) {
      // An advisory: a pair the contrast parser cannot read (an empty value) is skipped, never thrown.
      let ratio: number;
      try {
        ratio = contrastRatio(concrete[fg] || '#000000', concrete[bg] || '#ffffff');
      } catch {
        continue;
      }
      if (ratio < 4.5) {
        warnings.push(`${label}: contrast ${ratio.toFixed(2)}:1 is below WCAG AA (4.5:1)`);
      }
    }
    return { ok: true, warnings, errors: [] };
  }

  /** The draft built into a definition, or `undefined` if its fields break the rule or building throws. */
  private checkedDraft(draft: ThemeDraft): ColorThemeDefinition | undefined {
    if (draftSyntaxError(draft) !== undefined) {
      return undefined;
    }
    try {
      return this.draftToDefinition(draft);
    } catch {
      return undefined;
    }
  }

  private draftFrom(src: ColorThemeDefinition, fallbackName: string): ThemeDraft {
    return {
      id: `user.${String(++this.draftCounter)}.${Math.random().toString(36).slice(2, 8)}`,
      name: src.name ?? fallbackName,
      mode: src.mode,
      seeds: { ...(src.tokens.ref?.seeds ?? {}) },
      semantic: { ...(src.tokens.semantic ?? {}) },
      component: { ...(src.tokens.component ?? {}) },
    };
  }

  /**
   * Build a concrete {@link ColorThemeDefinition} from a draft — seeds regenerate full `--sc-ref-*`
   * ramps (all 11 steps each, so semantic refs like `var(--sc-ref-brand-600)` resolve). The curated
   * `series` palette is not draft-editable yet (a later slice); the built-in base's series survives the
   * merge, so `--sc-ref-series-*` still resolve.
   */
  private draftToDefinition(draft: ThemeDraft): ColorThemeDefinition {
    const ramps: Record<ScVar, string> = {};
    for (const [seedName, hex] of Object.entries(draft.seeds)) {
      for (const [step, value] of Object.entries(generateRamp(hex))) {
        ramps[`--sc-ref-${seedName}-${step}` as ScVar] = value;
      }
    }
    return {
      id: draft.id,
      name: draft.name,
      kind: 'color',
      mode: draft.mode,
      provenance: 'user',
      tokens: {
        ref: { seeds: { ...draft.seeds }, ramps },
        semantic: { ...draft.semantic },
        component: { ...draft.component },
      },
    };
  }
}
