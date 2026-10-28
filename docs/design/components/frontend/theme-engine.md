# Theme Engine

**Package**: `@soliscode/theme`.

## Responsibility

Owns the two independent theming axes — **color** and **density** (compact/normal/spacious) — as CSS
custom-property token sets applied per window, and owns the lifecycle of **user-owned color themes**
(create/copy/edit/save) backed by the Theme service. Resolves color through CSS `var()` reference
chains, bridges the semantic tier into AntD's ConfigProvider, and derives the ECharts theme — so
every component, framework or AntD or canvas, renders from one token source.

> **Color model (ADR-0020, refining ADR-0017).** The color axis is a **two-tier-editable palette**:
> the editable layer is **Tier 1 — ~15 AntD-v5-aligned semantic anchors** (`--sc-color-primary`,
> `--sc-color-bg-{base,surface,elevated}`, `--sc-color-border{,-strong,-subtle}`,
> `--sc-color-text{,-secondary,-disabled}`, `--sc-color-{success,warning,error,info}`,
> `--sc-color-selected`, `--sc-color-overlay`); **Tier 2 — component tokens** (`--sc-table-*`,
> `--sc-dock-*`, `--sc-form-*`, `--sc-chart-*`, and the retained finance domain tokens
> `--sc-up`/`--sc-down`/`--sc-flash-*`) each default to (alias) a Tier-1 anchor. **Tier 0 — seed→ramp
> OKLCH generation is optional** (a brand-reskin convenience), no longer the default editing surface.
> The chart categorical `series` ramp (8–10 hues) is its own palette. Full token tables + values are in
> ADR-0020.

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
  registerThemes(themes: ThemeDefinition[]): SkippedTheme[]; // built-in + app "themes"; returns the refused
  loadUserThemes(): Promise<SkippedTheme[]>;            // owner's themes via the store; returns the refused
  unusableThemes(): readonly UnusableTheme[];           // saved themes refused at load, deletable (#310)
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
  preview(draft: ThemeDraft): boolean;                   // live :root swap without saving; false = refused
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

**Two-tier-editable tokens on `:root` via `var()` chains (ADR-0020, refining ADR-0017).** The color
axis has two everyday tiers plus an optional generator tier: **Tier 1 — semantic anchors**
(`--sc-color-primary`, `--sc-color-bg-{base,surface,elevated}`, `--sc-color-border{,-strong,-subtle}`,
`--sc-color-text{,-secondary,-disabled}`, `--sc-color-{success,warning,error,info}`,
`--sc-color-selected`, `--sc-color-overlay`) — the editable layer, AntD-v5-aligned, carrying the
light/dark values (`-strong` is the heavier border step for edges that must read at a glance —
the dock chrome's tab/group boundaries, #106); **Tier 2 — component** (`--sc-table-*`, `--sc-dock-*`, `--sc-form-*`,
`--sc-chart-*`, and the finance domain tokens `--sc-up`/`--sc-down`/`--sc-flash-*`/`--sc-grid-*`) each
defaulting from a Tier-1 anchor — e.g. `--sc-table-header-bg: var(--sc-color-bg-base)`,
`--sc-up: var(--sc-color-success)`, `--sc-grid-up: var(--sc-up)` — so overriding an anchor cascades to
components natively. **Tier 0 — optional seeds**: a theme may carry `ref` seeds that generate a
`--sc-ref-<seed>-<step>` ramp (OKLCH) for a brand reskin, but a theme that sets the anchors directly
needs none. The categorical chart `series` ramp (`--sc-ref-series-1..N`) is its own palette. For
**DOM styling there is no JS resolution and no recompute** (the browser resolves `var()`). Built-in
base sets (light, dark, three densities) ship with the package; a theme overlays only the tokens it
overrides. Applying a theme writes the merged map onto `document.documentElement.style` in one batch.
All framework component CSS consumes only `--sc-*` variables — switching themes is a variable swap,
never a stylesheet swap or React re-render.

**The dock chrome bridge (#106).** Dockview styles its chrome from its own `--dv-*` variables, and
stock `dockview.css` gives its theme classes literal palettes only — left alone, the dock ignores
the theme entirely. The layout package injects a bridge stylesheet (`dock-theme.ts`, once per
document) that (a) binds the `--dv-*` chrome variables to the Tier-2 `--sc-dock-*` tokens under
both `dockview-theme-light|dark` classes — so app/user themes reach the dock through the normal
anchor cascade — and (b) draws the edges stock dockview lacks (it separates tabs and groups by
background contrast alone): tab dividers, the tab-bar/content boundary, and the group separator
are real 1px borders off `--sc-color-border-strong` (internal tab edges are the bridge's OWN 1px
divider — dockview's is dead in default horizontal docks (its rule needs a `dv-horizontal` class
the orientation setter only applies on a direction change) — scoped `:not(.dv-horizontal)` so if
dockview ever fixes that class its divider takes over and ours stops matching: exactly one can
render, edges never double; only the last tab carries a physical trailing border), and each
group's front tab carries an inset `--sc-dock-active-outline` accent. Secondary chrome (drop-target border color, icon hover, paneview header border) is bound
too; the floating-group variables are deliberately NOT bound — the shell does not expose floating
groups — and pick up bindings if that ever changes. Guards: the layout unit suite pins the
bindings; the theme e2e pins that the edges exist, follow the mode, and are exactly 1px between
adjacent tabs.

**Stored-theme key aliasing.** Themes saved before ADR-0020 reference the old anchor names; the engine
applies a **read-time alias map** (old→new, e.g. `--sc-color-bg`→`--sc-color-bg-base`,
`--sc-color-text-muted`→`--sc-color-text-secondary`, `--sc-sev-error`→`--sc-color-error`) when loading
a theme, so old documents keep resolving (additive, expand/contract per ADR-0015; the map is dropped a
release later).

**Concrete values for JS consumers.** AntD, ECharts, and the contrast lint need concrete colors,
not `var(--sc-ref-*)` strings, so on each apply/edit the engine resolves the token graph **once** to
a flat concrete map (`tokens()`), which `deriveAntdTheme`/`deriveEChartsTheme`/the contrast checker
consume. DOM elements still use the `var()` chains directly; only these JS bridges use the resolved
snapshot. (Resolution is a topological walk of the reference graph; cycles are rejected at
publish/save validation.)

**App-theme validation (fail-closed, #88).** `themes[]` in the Application Definition is validated at
**publish** by `MetadataValidator` (server): a theme's overlay is merged onto the built-in base of its
mode — a checked-in copy of the TS token base, kept in sync by the theme package's `token-base-drift`
test — and its reference graph is walked, rejecting a **token-reference cycle** and an **unresolved
reference**. The resolver's runtime rule differs deliberately: a dangling `var()` flattens to `''` at
runtime (tolerated) but is **rejected at publish** — pinned by the shared
`metadata/vectors/themes/` corpus run by both languages. As defence-in-depth, client registration is
**transactional**: a color theme whose merged map fails to flatten (a cycle) is **skipped** with a
diagnostic rather than registered, so a bad theme that slips past the server can never brick the shell
at boot — the app keeps running on the built-in base plus the app's valid themes. Server-side
tier-name matching, axis-sharing, and the WCAG AA contrast lint (doc 07) remain a follow-up; this is
the reference-graph check.

**Light/dark.** A color theme is **single-mode** (`mode: light|dark`); a light theme and a dark theme
are two entries that carry **mode-correct values directly on the semantic anchors** (light
`--sc-color-bg-base: #f5f5f5`; dark `#141414`) — light/dark lives in the anchor values, not in a ramp
remap. (A theme that opts into Tier-0 seeds may still express the difference as a semantic-remap over
shared ramps, but that is no longer the default.) The app designates a **default light and default
dark** theme id; `osSyncPair()` returns them and OS-sync (`prefers-color-scheme`) toggles between that
pair. Copying a theme preserves its `mode`; a user who wants both makes (or copies) one of each mode.

**Seed → ramp generation.** `generateRamp` expands a seed into a tonal ramp in a perceptual color
space (**OKLCH**) with contrast-aware step spacing. **Implemented in-house** (`oklch.ts`: a small
OKLCH↔sRGB converter with chroma-reduction gamut mapping) rather than via `culori`/`chroma.js` —
those were named only as example libraries (M6.31): the decision is "generate concrete values at
author/save time", which the in-house converter satisfies while avoiding a new npm dependency (the
pnpm `minimumReleaseAge` supply-chain gate + a license-check entry). Generation runs at **author/save
time** in the editor and at build time for built-ins, emitting concrete values — so there is **no
runtime `oklch()` dependency** and built-in themes may hand-tune any generated step. The categorical
data-viz palette (`--sc-ref-series-*`) is curated, not generated.

**Two axes, independently switchable.** The engine holds `(colorId, densityId)`; the resolved color
map is `(optional ref seeds→ramps) ⊕ semantic anchors ⊕ component aliases ⊕ series`, applied alongside
the independent density map `densityBase ⊕ densityTheme`. Axes never define the same token (color is
`--sc-color-*`/component color tokens/`--sc-ref-*`; density is `--sc-row-height`/`--sc-pad`/
`--sc-font-size`/control heights); violations rejected at publish/save validation.

**Selection persistence (#89).** The engine is a pure applier — it does **not** persist the active
selection. The color + density *selection* persists as two framework-emitted, **global-scoped** settings
(`theme.color` / `theme.density`) through the settings framework, following the user across reloads and
windows. They are **string** settings (theme ids are dynamic — user/app themes load asynchronously — and
an enum would discard a persisted id absent from its `values` at load) and — since ADR-0023 — **visible
Appearance rows** rendered by engine-driven dropdown widgets, the same control the topbar pin strip
shows (#109/#110). The switcher is not an independent applier: it **writes
the setting**, and a shell effect applies the effective value to the engine (`setColorTheme`/`setDensity`)
— one authority, so a local pick, a cross-window sync, and a boot restore all flow the same way. A
per-device **localStorage fast-path** applies the last-known selection before the async settings load
resolves (so the shell paints the user's theme, not the app default, then swaps); the server setting
**wins** once loaded (it write-mirrors back to the cache), so a stale/cross-device cache self-corrects.

**AntD ConfigProvider bridge (semantic tier).** `deriveAntdTheme` maps the **semantic anchors** onto
AntD v5 seed tokens near-1:1: `--sc-color-bg-base→colorBgBase`+`colorBgLayout` (the canvas),
`--sc-color-bg-surface→colorBgContainer`, `--sc-color-bg-elevated→colorBgElevated`,
`--sc-color-text→colorText`, `--sc-color-text-secondary→colorTextSecondary`,
`--sc-color-border→colorBorder`, `--sc-color-border-subtle→colorBorderSecondary`,
`--sc-color-primary→colorPrimary`, `--sc-color-{success,warning,error,info}→colorSuccess/Warning/Error/Info`,
`mode:'dark'→theme.darkAlgorithm`; density maps to `componentSize` plus
`controlHeight`/`fontSize`/`padding` from `--sc-row-height`/`--sc-pad`/`--sc-font-size`. AntD-aligned
anchor values keep this mapping near-lossless. The app shell wraps each window's React tree in `<ConfigProvider theme={derived}>`;
this is the *only* React-visible theme state, changing only on axis switch (low rate).

**Theme editor and user-theme store.** The engine builds owner-editable `ThemeDraft`s
(`createTheme`/`copyTheme`) and previews them live (`preview` → `:root` swap, no save). The primary
editing surface is the **Tier-1 semantic anchors** (ADR-0020) — the ~15 `--sc-color-*` values that
reskin the app; an **optional advanced panel** edits Tier-0 seeds, which regenerate ramps via
`generateRamp` (OKLCH). **Persistence is an injected `ThemeStore` port** — the engine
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

**The UI font is a standard property, not a token (#225, [ADR-0041](../../decisions/adr-0041-ui-font-is-a-standard-property.md)).**
Nothing used to set `font-family` on `html` or `body` in any app, so every surface that did not declare
its own inherited the UA default: measured, `body`, the dockview tabs and titles, the tab bar, the group
view, the **panel header** and the **view toolbar** all computed to `Times`, while the grid and the
statusbar computed to `system-ui` because they each hardcoded it — `system-ui, sans-serif` appeared at
**eleven sites in seven files**. `applyTo` now writes `font-family` to the document root alongside
`color-scheme`, from one exported constant (`UI_FONT_FAMILY`), so every registered target — the main
window and each detached dialog window — gets it on the same recompute path.

It is **not** a theme token: a family varies by neither axis, and the partition above forces a token
onto exactly one of them, where #134's argument says it would be frozen into every saved user theme of
that axis. One consequence worth stating: `mergeTokens` is unchanged, so `token-base-v1.json` needs no
regeneration and publish validation is untouched.

The root, not `body`, and the distinction is load-bearing: the engine writes an **inline** declaration,
which beats an author rule, so the pre-boot literals the shell HTML carries (`applyTo` runs from a
passive effect, so the first paint has no font from the engine) sit on `html` and are superseded once it
boots. A `body { font-family }` rule would beat that inheritance and pin the literal forever. Four pages
carry such a literal — the two `shell.html` files for the first frame, and `demo/index.html` plus
`dev-harness/index.html`, which run **no engine at all** — and `ui-font-drift.test.ts` pins each copy
against the constant. `SolisGrid` keeps a family of its own for the same no-engine reason, interpolated
from the constant rather than copied.

Two surfaces the root declaration cannot reach, both stated rather than inherited: **form controls**
(`<button>`/`<input>`/`<select>`/`<textarea>` do not inherit `font-family` — the shell injects one
`font-family: inherit` rule per document beside each `applyTo`, because several framework-rendered raw
controls do not set it themselves) and **canvas text** (ECharts draws its labels on a canvas, so the
derived theme states `textStyle.fontFamily`, required on `EChartsTheme` so a deriver cannot omit it).
The second is invisible to any computed-style check, there being no element to compute.

Font **size** is unaffected: see the dock rule below, which stands.

**Dock chrome sizing — density compresses SPACING, never scale (#134).** The dock's tokens were
colour-only, so panel tabs rendered identically at every density: measured, the tab strip is
**35px** and each tab spends **93px of chrome around a 51px title** at compact *and* normal, while
the density tokens underneath move (`--sc-row-height` 28→22, `--sc-pad` 8→4, `--sc-font-size`
13→12). Three sizing tokens close that gap — and they are **density-axis** tokens, declared in
`DENSITY_COMPACT/NORMAL/SPACIOUS` beside `--sc-row-height`, with literal values:

| token | compact | normal | spacious | binds |
|---|---|---|---|---|
| `--sc-dock-tabbar-height` | 24px | 28px | 32px | `--dv-tabs-and-actions-container-height` |
| `--sc-dock-tab-pad-x` | 2px | 4px | 6px | `.dv-tab` horizontal padding (no `--dv-*` exists) |
| `--sc-dock-tab-gap` | 2px | 4px | 6px | `.sc-panel-tab`'s inter-control gap |

**Why the density axis and not the Tier-2 component map**, where the other `--sc-dock-*` tokens
live: Tier 2 is defined as component tokens *defaulting from a Tier-1 anchor* (§Tiers), the axis
partition already assigns control heights to density (§Axes), doc 07 constrains token values to
literal colours or `var()` colour references, and ADR-0017/themes.md T1 state the axes **share no
tokens** and user themes are colour-only. A sizing token in the colour map would violate all four —
and concretely, `ThemeEngine.draftFrom` copies the component map into every user draft, so each
saved *colour* theme would permanently freeze the dock's geometry. Literals per density also avoid
a cross-axis `var()` edge, which would falsify the validator's "built-ins carry no cross-axis
edges" premise (`MetadataValidator`, cycle detection). The `--sc-dock-*` prefix therefore now spans
both axes: colours in the component map, sizes here.

**Height derivation.** The ladder is `20px + --sc-pad` (24 / 28 / 32), where `20px` is the tab
controls' hit target (#118/#120). The 1px #107 tab/content boundary comes OUT of that padding, so
real clearance around the control is `--sc-pad − 1` (3 / 7 / 11px) — compact keeps the control
whole with 3px to spare. This is
deliberately NOT the existing `--sc-control-height` ladder (24/32/40): that one sizes form
controls, whose target is 24-40px; the dock's own controls are 20px icon buttons.

**Every density moves, not just compact** — the reporter confirmed normal is oversized too, so the
default strip tightens 35 → 28px and spacious lands at 32px. Today's 35px is not a considered value
at any density: it is dockview's stock literal, which no density ever reached.

**What density must NOT do to dock chrome**: the 20×20 hit targets, the link indicator's glyph, the
12px pop-out/close glyphs, and the 13px tab text all keep their size at every density. Binding
`--dv-tabs-and-actions-container-font-size` to `--sc-font-size` is specifically rejected — it would
render tab text at 12px in compact, i.e. zoom the chrome out rather than tighten it, and small
targets are the first thing to become unclickable. **Compact means less whitespace, not a smaller
UI.** This is a deliberate divergence from the GRID, where density does scale row height and text
(a data surface trades legibility for rows-on-screen; chrome has no such trade — it is the same
handful of controls either way).

An app-authored density theme that declares only some tokens keeps the rest of the **normal**
ladder — `mergeTokens` layers `DENSITY_NORMAL` first, then the selection — so a partial density
theme is valid and inherits normal's dock chrome rather than erroring. That is the cost of literals
over a `calc()` formula (which would have tracked `--sc-pad` automatically) and it is accepted:
doc 07 documents the fuller token set so an app author sizing its own density knows the dock knobs
exist.

Adding these keys changes `mergeTokens(THEME_*, DENSITY_NORMAL)`, so
`server/.../theme/token-base-v1.json` is **regenerated as part of the change** (the #88 drift
guard). The merged map is written to `:root` verbatim, so the browser resolves the values and a
density switch re-resolves live with no JS recompute.

**ECharts derivation.** `deriveEChartsTheme` produces a theme object (background, text, axis,
grid, palette from `--sc-ref-series-*`, and — since #132 — a
`gauge: { title: { color, fontSize } }` entry) registered with
`echarts.registerTheme('sc-active', ...)`; charts re-init on change (see [charts](charts.md)). The same
object reaches panel packs as `ctx.theme.echarts()` (ADR-0045, #274), so a pack's chart matches the
core ones; the up/down candle colours left the theme with candlestick and are now the finance pack's
settings, defaulting to `--sc-chart-up`/`--sc-chart-down`.

The `gauge.title` entry styles the dial's region NAME (charts.md §Gauge dial label): ECharts
themes are keyed BY SERIES TYPE, which is what lets a canvas-drawn label pick up the active theme
at all — the chart option builder takes no theme argument. Without it the label falls back to
ECharts' own defaults (a fixed secondary colour at 16px), which is wrong in dark mode and,
because the size feeds the dial's clearance and truncation geometry, wrong dimensionally too. It
therefore carries the same obligations as the rest of this map: the **density** axis supplies the
size (`--sc-font-size`: 12/13/14px), the dark palette supplies its own colour, and both are
covered by the theme snapshot tests.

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
  impossible at runtime. A malformed value is refused at publish (app themes) and at registration,
  save and preview (every theme): "Token values" below.
- A window missed a change event (worker hiccup): engines reconcile on settings-store sync; token
  writes are idempotent.

## Token values (#310)

A token value reaches places that are not CSS declarations, so its SYNTAX is a security boundary,
not only a correctness one. Measured before #310:

- **AntD**: `deriveAntdTheme` hands token values to AntD's CSS-in-JS, which writes them verbatim into
  a generated `<style>` element. `--sc-color-bg-surface: red;}body{display:none}.x{color:red` produced
  `--ant-color-bg-container:red;}body{display:none}.x{…`, a rule that hides the whole page; any CSS
  rule could be injected the same way.
- **ECharts**: `deriveEChartsTheme` hands them to ECharts as the series palette and tooltip colours,
  which ECharts writes into HTML `style` attributes. `--sc-ref-series-1:
  red;position:fixed;inset:0;z-index:2147483647` produced a tooltip marker carrying those
  declarations.
- The other consumers of resolved tokens (`engine.tokens()`): the pack contract's `ctx.theme.token`
  and `ctx.theme.echarts()` (pack-view.ts), the AntD bridge in each window (app-shell.tsx,
  dialog-window-shell.tsx), the core charts (solis-chart.tsx), `:root` custom properties (the
  engine's `applyTo`), and the grid's row height (grid.ts, `parseInt`, refuses `<= 0`).

An APP theme (doc 07 `themes[]`) is published once and registered by every client of the app, so
before #310 a theme author could inject CSS into every user's page. A USER theme (the theme editor)
reaches only its owner (stored per `(subject, appId)`), but is held to the same rule.

**The rule.** Every token NAME matches `--sc-[a-z0-9-]+`, and every seed NAME `[a-z0-9-]+` (a seed's
name becomes part of its ramp's token names, `--sc-ref-<seed>-<step>`). Every token VALUE, as written
in the theme, is at most 200 characters (none built-in exceeds 30) and is:

- empty (the interpreter and the server drop an empty value; in a user theme an empty value blanks
  the token, which the bridges treat as absent); or
- exactly one reference `var(--sc-[a-z0-9-]+)` (the resolver's own pattern); or
- a literal of its theme's KIND:
  - **color theme**: `#rgb`, `#rrggbb`, or a lowercase `rgb()`/`rgba()` of three or four plain
    numbers (optional sign, digits, at most one point with a digit after it) separated by spaces, tabs,
    newlines, commas or `/`. The separators are lenient (`rgb(1,,2,3)` passes, which CSS would drop):
    harmless, since no separator can carry anything. That is a strict subset of what the theme package's own parser reads (oklch.ts: the contrast advisory and
    the ramp generator) and what AntD and ECharts take as given, and it is everything in use today
    (the built-ins use `#rrggbb`, `rgba()` and `var()`; the editor emits `#rrggbb` or `rgba()`).
    Wider forms (`hsl()`, `oklch()`, named colours, `#rgba`) are refused for now: the design review
    found them throwing in the editor's contrast check (in its render path, with no error boundary,
    which would blank the shell) and degrading AntD's derived palette to near-black. Widening the
    grammar later is additive; narrowing a published one is not.
  - **density theme**: a non-negative length in `px` (`28px`, `0`, `13.5px`), the only unit the
    built-ins use and the grid reads.

Value POSITIONS checked, all that any reader takes a value from: a color theme's `tokens.series`
(top level, which the resolver prefers) and `tokens.ref.series`, `tokens.ref.seeds` (literal colours
only, no reference: the ramp generator does not resolve), `tokens.ref.ramps`, `tokens.semantic` and
`tokens.component`; a density theme's `tokens`. Before #310 the client's interpreter dropped a
top-level `tokens.series`, so doc 07's own example palette did nothing; both sides now read it. A
NON-STRING value is dropped by the interpreter and skipped by the server for app themes (it never
reaches a sink), and refuses the whole theme in the client engine (a user theme from the store, which
the interpreter never sees). Whitespace is spelled out (`[ \t\n\r\f]`), never `\s`, which differs
between Java and JavaScript.

No accepted value contains `;`, `{`, `}`, `"`, `'`, `<`, `>`, `\`, `*`, `@`, `:`, `=`, `&`, `!` or
`url(`, so none can leave a declaration, a rule, a comment, `<style>` text or an attribute. The
induction: a reference is the WHOLE value, so the resolver replaces it with another value that
obeys the rule (references may cross axes, so "obeys the rule" means either kind's grammar), or with
`''`; aliasing (alias.ts) maps a reference to a reference; the ramp generator turns a valid seed into
`#rrggbb` (oklchToHex). So every RESOLVED value obeys the rule too, and neither side needs to resolve
a theme to check it. The built-ins and the server's bundled token base are the base case, and tests
check both.

**Where it is enforced.** The same rule in both languages (`token-values.ts`,
`ThemeTokenValues.java`), pinned by `metadata/vectors/themes/token-values-v1.json` (names, values,
the length cap, and forbidden characters both runners insert at the start, middle and end of every
valid value) and by hostile whole-theme cases in `metadata/vectors/themes/validation-cases-v1.json`,
which both run through their real pipelines:

- **Server, at publish** (`MetadataValidator.validateThemes`): an app theme with an invalid name or
  value is rejected, naming the position and the token, never the value. Not version-gated: it
  applies at every `metadataVersion`, as a security rule (the ADR-0026 precedent). Publishing runs
  at boot for the bundled definition (`MetadataService.publishBundled`), so a deployment whose own
  bundled definition uses a refused form (`hsl()`, `color-mix()`, a composite value) fails to start
  after upgrading, naming the token; no definition in this repository declares themes. A
  caller-visible change for the next release's notes.
- **Server, at a user-theme save** (`ThemeService.put`): a document that is not a JSON object or
  breaks the rule is not saved (an empty WS_RESULT, as a resource-limit rejection). Only the owner
  can load a user theme, so this is a second layer, but it keeps the rule true if themes are ever
  shared, exported, listed by an admin, or promoted to app themes.
- **Client, at registration** (`ThemeEngine.registerThemes`): shape and syntax are checked BEFORE
  aliasing (aliasing calls string methods, so a malformed stored theme used to throw mid-batch), and
  an invalid theme is skipped and returned as skipped, like a cyclic one. `loadUserThemes` returns
  the skipped list, and both shells log why a saved theme is missing.
- **Client, in the editor**: `validateDraft` and `preview` never throw (the editor calls
  `validateDraft` while rendering). They check the draft's own fields before its seeds reach the ramp
  generator, catch anything building it throws, and skip a contrast pair they cannot parse.
  `validateDraft` reports a broken value as an error, so `saveTheme` refuses it. `preview` returns
  `false` and applies nothing, since it writes the draft to `:root` and the bridges. The seed picker
  has alpha disabled, so it emits `#rrggbb` (the rule allows any colour literal as a seed; an
  alpha-bearing 8-digit hex is not one). That and the shells' logging of skipped themes are
  UNCOVERED by tests (UI wiring; the engine side of each is tested).
- **Client, saved themes the rule now refuses**: `loadUserThemes` keeps them as `unusableThemes()`.
  They still exist in the store and count toward the user's cap, but no picker can reach them, so the
  editor lists them ("Saved themes that can no longer be used") with a Delete button, and
  `deleteTheme` accepts their ids. Before #310 a cyclic saved theme (#88) was orphaned the same way.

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
