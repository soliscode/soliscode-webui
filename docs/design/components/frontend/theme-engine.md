# Theme Engine

**Package**: `@soliscode/theme`.

## Responsibility

Owns the two independent theming axes — **color** (light/dark + named variants) and **density**
(compact/normal/spacious) — as CSS custom-property token sets applied per window, sourced from
metadata-defined themes. Bridges tokens into AntD's ConfigProvider and derives the ECharts theme
so every component, framework or AntD or canvas, renders from one token source.

## Public interface

```ts
interface ThemeEngine {
  registerThemes(themes: ThemeDefinition[]): void;   // from Application Definition "themes"
  setColorTheme(id: string): void;                   // e.g. 'theme.dark'
  setDensity(id: string): void;                      // e.g. 'density.compact'
  current(): { color: string; density: string };
  tokens(): Readonly<Record<string, string>>;        // resolved merged token map
  onChange(cb: (axis: 'color'|'density') => void): Unsubscribe;
  applyTo(win: Window): void;                        // per-window application
}
interface ThemeDefinition {                          // doc 07 "themes" entry
  id: string; kind: 'color'|'density'; mode?: 'light'|'dark';
  tokens: Record<`--sc-${string}`, string>;
}
function deriveAntdTheme(tokens: TokenMap, density: string): ThemeConfig; // ConfigProvider
function deriveEChartsTheme(tokens: TokenMap): object;                    // see charts.md
function useToken(name: `--sc-${string}`): string;                        // rare React consumers
```

## Internal design

**Token sets on `:root`.** Built-in base token sets (light, dark, three densities) ship with the
package; metadata themes (doc 07 `themes` array) overlay them — a metadata theme only needs the
tokens it overrides. Applying a theme writes the merged map onto `document.documentElement.style`
(one batch via `cssText` composition) under the `--sc-*` namespace: colors (`--sc-bg`,
`--sc-fg`, `--sc-up`, `--sc-down`, severity colors, flash colors), density (`--sc-row-height`,
`--sc-pad`, `--sc-font-size`, control heights). All framework component CSS consumes only these
variables — switching themes is a variable swap, never a stylesheet swap or React re-render of
panel content.

**Two axes, independently switchable.** The engine holds `(colorId, densityId)` in the
application-state Zustand store; the resolved token map is
`base(mode) ⊕ colorTheme.tokens ⊕ densityBase ⊕ densityTheme.tokens`. Axes never define the same
token (the schema partitions token names by `kind`; violations rejected at metadata publish
validation).

**AntD ConfigProvider bridge.** `deriveAntdTheme` maps tokens into AntD's token system:
`--sc-bg→colorBgBase`, `--sc-fg→colorTextBase`, accent/severity→`colorPrimary`/`colorError`/...,
`mode:'dark'`→`theme.darkAlgorithm`; density maps to `componentSize` plus
`controlHeight`/`fontSize`/`padding` tokens derived from `--sc-row-height`/`--sc-pad`/
`--sc-font-size`. The app shell wraps each window's React tree in
`<ConfigProvider theme={derived}>`; this is the *only* React-visible theme state, and it changes
only on axis switch (low rate, acceptable re-render).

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
grid, palette from `--sc-series-*`, up/down colors for candlesticks) registered with
`echarts.registerTheme('sc-active', ...)`; charts re-init on change (see [charts](charts.md)).

## Interactions

- [app-shell](app-shell.md): registers metadata themes at boot; wraps windows in ConfigProvider.
- [settings-framework](settings-framework.md): theme selection lives as global settings; changes
  arrive via the settings event bus and persist via `WS_*`.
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
