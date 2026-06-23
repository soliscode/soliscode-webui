# Theme Engine

**Package**: `@soliscode/theme`.

## Responsibility

Owns the two independent theming axes — **color** (a three-tier token hierarchy, light/dark +
named variants) and **density** (compact/normal/spacious) — as CSS custom-property token sets
applied per window, and owns the lifecycle of **user-owned color themes** (create/copy/edit/save)
backed by the Theme service. Resolves the color hierarchy through CSS `var()` reference chains,
generates ramps from seed colors, bridges the semantic tier into AntD's ConfigProvider, and derives
the ECharts theme — so every component, framework or AntD or canvas, renders from one token source
(ADR-0017).

## Public interface

```ts
// @soliscode/theme is dependency-free (graph: theme = —, modules/README.md). It never imports
// @soliscode/connection; persistence is an injected port implemented by @soliscode/settings.
interface ThemeStore {                                // impl in @soliscode/settings over connection
  list(): Promise<ThemeDefinition[]>;                 // owner's saved color themes
  put(theme: ThemeDefinition): Promise<string>;       // owned themes only
  delete(id: string): Promise<void>;
}

interface ThemeEngine {
  constructor(store: ThemeStore);                      // persistence injected (no connection import)
  registerThemes(themes: ThemeDefinition[]): void;     // built-in + Application Definition "themes"
  loadUserThemes(): Promise<void>;                      // pulls owner's themes via the injected store
  list(kind: 'color'|'density'): ThemeSummary[];        // built-in + app + user, with provenance
  setColorTheme(id: string): void;                      // built-in/app/user color theme id
  setDensity(id: string): void;                         // e.g. 'density.compact'
  osSyncPair(): { light: string; dark: string };        // app-designated default light/dark ids (T14)
  current(): { color: string; density: string };
  tokens(): Readonly<Record<string, string>>;           // CONCRETE resolved values (refs flattened)
  onChange(cb: (axis: 'color'|'density') => void): Unsubscribe;
  applyTo(win: Window): void;                            // per-window :root application

  // User-theme authoring (color axis; owner-only). Editor UI lives in @soliscode/settings.
  createTheme(seed?: ThemeDefinition): ThemeDraft;       // new, or copied from any visible theme
  copyTheme(id: string): ThemeDraft;                     // built-in/app/user -> owned editable copy
  preview(draft: ThemeDraft): void;                      // live :root swap without saving
  saveTheme(draft: ThemeDraft): Promise<string>;         // -> store.put; owned only
  deleteTheme(id: string): Promise<void>;                // -> store.delete; owned only
}

// Discriminated by `kind`; user themes share these shapes (doc 07 "themes" entry).
type ThemeDefinition = ColorThemeDefinition | DensityThemeDefinition;
interface ThemeBase {
  id: string;
  provenance?: 'builtin'|'app'|'user'; owner?: string; appId?: string; // user themes: (owner, appId)
}
interface ColorThemeDefinition extends ThemeBase {
  kind: 'color'; mode: 'light'|'dark';                    // color themes are single-mode
  tokens: { ref?: RefTokens; semantic?: SemanticTokens; component?: ComponentTokens };
}
interface DensityThemeDefinition extends ThemeBase {
  kind: 'density';                                        // no mode
  tokens: Record<`--sc-${string}`, string>;              // flat
}
interface RefTokens {                                     // tier 1
  seeds: Record<string, string>;                          // named seed colors -> generate ramps
  ramps?: Record<string, string>;                         // optional overrides of generated steps
  series?: string[];                                      // curated categorical data-viz palette
}
type SemanticTokens  = Record<`--sc-color-${string}`, string>; // tier 2: literal or var(--sc-ref-*)
type ComponentTokens = Record<`--sc-${string}`, string>;       // tier 3: literal or var(--sc-color-*)

function generateRamp(seedHex: string, steps?: number): Record<string, string>; // OKLCH/HCT
function deriveAntdTheme(resolved: TokenMap, density: string): ThemeConfig; // from concrete semantic
function deriveEChartsTheme(resolved: TokenMap): object;                    // from concrete semantic
function useToken(name: `--sc-${string}`): string;                         // rare React consumers
```

## Internal design

**Three-tier tokens on `:root` via `var()` chains (ADR-0017).** The color axis is three tiers:
**tier 1** primitive ramps + categorical, where each named seed generates step variables
`--sc-ref-<seed>-<step>` (e.g. `--sc-ref-neutral-50..950`) plus `--sc-ref-series-1..N`; **tier 2**
semantic (`--sc-color-*`, `--sc-up`/`--sc-down`, severity, flash) each defaulting from a ref step;
**tier 3** component (`--sc-grid-*`, `--sc-chart-*`) each defaulting from a semantic token. Defaults
are expressed as references — `--sc-color-positive: var(--sc-ref-green-600)`,
`--sc-grid-up: var(--sc-color-positive)` — so overriding any tier cascades to lower tiers natively.
For **DOM styling there is no JS resolution and no recompute** (the browser resolves `var()`).
Built-in base sets (light, dark, three densities) ship with the package; a theme overlays only the
tokens it overrides (seeds alone for a reskin, or semantic/component for detail). Applying a theme
writes the merged map onto `document.documentElement.style` in one batch (`cssText` composition).
All framework component CSS consumes only `--sc-*` variables — switching themes is a variable swap,
never a stylesheet swap or React re-render.

**Concrete values for JS consumers.** AntD, ECharts, and the contrast lint need concrete colors,
not `var(--sc-ref-*)` strings, so on each apply/edit the engine resolves the token graph **once** to
a flat concrete map (`tokens()`), which `deriveAntdTheme`/`deriveEChartsTheme`/the contrast checker
consume. DOM elements still use the `var()` chains directly; only these JS bridges use the resolved
snapshot. (Resolution is a topological walk of the reference graph; cycles are rejected at
publish/save validation.)

**Light/dark.** A color theme is **single-mode** (`mode: light|dark`); a light theme and a dark
theme are two theme entries that may share the same mode-agnostic tier-1 ramps but carry different
semantic mappings (light: `--sc-color-bg: var(--sc-ref-neutral-50)`; dark:
`var(--sc-ref-neutral-950)`) — this is the "semantic remap over shared ramps." The app designates a
**default light and default dark** theme id; `osSyncPair()` returns them and OS-sync
(`prefers-color-scheme`) toggles between that pair. Copying a theme preserves its `mode`; a user
who wants both makes (or copies) a theme of each mode.

**Seed → ramp generation.** `generateRamp` expands a seed into a tonal ramp in a perceptual color
space (**OKLCH**) with contrast-aware step spacing. **Implemented in-house** (`oklch.ts`: a small
OKLCH↔sRGB converter with chroma-reduction gamut mapping) rather than via `culori`/`chroma.js` —
those were named only as example libraries (M6.31): the decision is "generate concrete values at
author/save time", which the in-house converter satisfies while avoiding a new npm dependency (the
pnpm `minimumReleaseAge` supply-chain gate + a license-check entry). Generation runs at **author/save
time** in the editor and at build time for built-ins, emitting concrete values — so there is **no
runtime `oklch()` dependency** and built-in themes may hand-tune any generated step. The categorical
data-viz palette (`--sc-ref-series-*`) is curated, not generated.

**Two axes, independently switchable.** The engine holds `(colorId, densityId)` in the
application-state Zustand store; the resolved color map is
`ref(seeds→ramps) ⊕ semantic(mode) ⊕ component ⊕ themeOverrides`, applied alongside the
independent density map `densityBase ⊕ densityTheme`. Axes never define the same token (color is
`--sc-ref-*`/`--sc-color-*`/component color tokens; density is `--sc-row-height`/`--sc-pad`/
`--sc-font-size`/control heights); violations rejected at metadata publish/save validation.

**AntD ConfigProvider bridge (semantic tier).** `deriveAntdTheme` maps the **semantic** tokens into
AntD's token system: `--sc-color-bg→colorBgBase`, `--sc-color-text→colorTextBase`,
accent/severity→`colorPrimary`/`colorError`/..., `mode:'dark'`→`theme.darkAlgorithm`; density maps
to `componentSize` plus `controlHeight`/`fontSize`/`padding` from `--sc-row-height`/`--sc-pad`/
`--sc-font-size`. Mapping at the semantic tier (not primitives) keeps the bridge stable as themes
restyle seeds. The app shell wraps each window's React tree in `<ConfigProvider theme={derived}>`;
this is the *only* React-visible theme state, changing only on axis switch (low rate).

**Theme editor and user-theme store.** The engine builds owner-editable `ThemeDraft`s
(`createTheme`/`copyTheme`) and previews them live (`preview` → `:root` swap, no save); seed edits
regenerate ramps via `generateRamp`. **Persistence is an injected `ThemeStore` port** — the engine
imports no `@soliscode/connection` (graph: theme = —); the **`ThemeStore` implementation and the
editor UI live in `@soliscode/settings`** (sibling of the settings dialog, where theme selection
already lives), persisting over the connection's `WS_*` resource CRUD to the owner-scoped
`ThemeRepository` ([repository-and-audit](../../components/backend/repository-and-audit.md)).
`saveTheme`/`deleteTheme` delegate to the store (owned themes only); built-in/app themes are
read-only (copy-to-edit). User themes are keyed by **(owner, appId)** so a theme created in one app
isn't surfaced in an unrelated one; `loadUserThemes()` pulls the current app's themes at boot, so
`list()` shows built-in + app + user with provenance. Create/copy/save/delete/select are
`ACTION_LOG` events (Q4).

**Runtime switching and live propagation.** `setColorTheme`/`setDensity` are backed by settings
(`global` scope, user-selectable per doc 05); the settings event bus triggers the engine, which:
(1) re-writes `:root` variables in every registered window, (2) updates the ConfigProvider value,
(3) emits `onChange` — charts re-derive their ECharts theme, the grid re-reads row height and
re-binds the virtualizer. Optional OS dark-mode sync subscribes to
`matchMedia('(prefers-color-scheme: dark)')` when the user selects "system".

**Per-window application.** Each top-level window runs its own engine instance reading the same
settings; `applyTo(win)` is called by the app shell at window boot and on change events relayed
through the worker, so all windows stay in lockstep without sharing DOM references.

**ECharts derivation.** `deriveEChartsTheme` produces a theme object (background, text, axis,
grid, palette from `--sc-ref-series-*`, up/down colors for candlesticks) registered with
`echarts.registerTheme('sc-active', ...)`; charts re-init on change (see [charts](charts.md)).

## Interactions

- [app-shell](app-shell.md): registers metadata themes at boot; wraps windows in ConfigProvider.
- [settings-framework](settings-framework.md): theme selection lives as global settings; changes
  arrive via the settings event bus and persist via `WS_*`.
- [settings-framework](settings-framework.md): provides the injected `ThemeStore` impl (user-theme
  CRUD over connection `WS_*` → owner-scoped `ThemeRepository`) and hosts the theme editor UI; the
  engine itself imports no connection (graph: theme = —).
- [charts](charts.md), [grid](grid.md), all `@soliscode/components`: consume `--sc-*` variables;
  charts additionally consume the derived ECharts theme.
- Metadata (doc 07): `themes` entries validated at publish; `METADATA_UPDATE` may add themes
  live (additive).

## Failure modes

- Unknown theme id in settings (theme removed from metadata): fall back to built-in default for
  that axis, notify once, keep the stored preference for if the theme returns.
- Partial token set: base-set merge guarantees every consumed token is defined; missing-token is
  impossible at runtime, malformed values are caught by publish-time validation.
- A window missed a change event (worker hiccup): engines reconcile on settings-store sync; token
  writes are idempotent.

## Performance notes

Theme switch is O(tokens) style writes + one ConfigProvider update per window — no panel-store
or data-plane involvement, no L3 impact. Variable-based CSS means zero per-frame theming cost
(R2). Contrast pairs in built-in themes are WCAG 2.1 AA-verified (Q5); metadata themes get a
publish-time contrast lint (warning, not rejection).

## Testing notes

Unit: merge order, AntD/ECharts derivation snapshots per (color × density), partition-violation
detection. Playwright: runtime switch across two windows asserting computed styles converge;
axe-core contrast checks for built-in themes (Q5); visual regression matrix in `dev-harness`
(grid + chart + forms per theme/density).
