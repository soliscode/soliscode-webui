# Themes

**Phase:** MVP

## Summary

Theming has two independent axes: **color themes** (light/dark and named variants) and **density
themes** (compact/normal/spacious). Both are named sets of CSS custom properties defined in the
Application Definition; all framework components consume only the variables, and AntD chrome is
bridged at a single seam. Architecture:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) (theming);
metadata: [../system/07-metadata-schema.md](../system/07-metadata-schema.md).

## User stories

- As a user, I run dark mode at compact density on my trading rig and light/spacious on my
  laptop, switching each independently.
- As an app author, I ship a branded color theme purely in metadata.
- As a user with my OS in dark mode, the app follows automatically if I want it to.

## Functional behavior

- T1. The active theme is the pair `(colorTheme, densityTheme)`; every combination of published
  color and density themes is valid — the axes share no tokens.
- T2. Each theme is a token set applied as CSS custom properties on `:root` of every top-level
  window (e.g. color: `--sc-bg`, `--sc-fg`, `--sc-up`, `--sc-down`, severity colors; density:
  `--sc-row-height`, `--sc-pad`, font-size scale). The framework publishes the canonical token
  catalog; metadata themes **overlay** the built-in base sets — they supply only the tokens they
  override (the base-set merge guarantees every required token is defined at runtime,
  [../components/frontend/theme-engine.md](../components/frontend/theme-engine.md)) and may add
  app-specific ones.
- T3. Built-in themes ship with the framework: `light`, `dark` (color) and `compact`, `normal`,
  `spacious` (density). Application Definitions may add named themes or override token values of
  built-ins via the `themes` block (`kind: "color" | "density"`).
- T4. **Data components** (grid cells, chart series, status strips, tickers) read tokens directly
  from CSS variables (and a JS mirror for canvas-rendered charts), so re-theming requires no
  data-plane work beyond a repaint.
- T5. **AntD chrome** (menus, dialogs, forms, toasts) is bridged in `@soliscode/theme`: the
  active token set maps into AntD ConfigProvider tokens; density maps to AntD component size and
  spacing tokens. AntD is the only consumer that needs mapping; nothing else imports AntD theme
  APIs (contains risk R8).
- T6. **User selection**: color and density are global-scope settings rendered in the settings
  dialog ([settings.md](settings.md)) as two independent pickers with live preview; changes apply
  immediately to all open windows via the settings event bus, without reload or resubscribe.
- T7. **OS sync**: an optional setting (`Follow OS light/dark`, default on) binds the color axis
  to `prefers-color-scheme`, choosing the app's designated default light/dark theme; manual
  selection turns sync off explicitly.
- T8. Theme selection persists server-side with user settings and applies on any device at login;
  before settings load, the shell applies the OS-preferred built-in to avoid a white flash.
- T9. **Contrast requirement**: all built-in themes meet WCAG 2.1 AA contrast (Q5 in
  [../system/03-nfr-and-slos.md](../system/03-nfr-and-slos.md)); CI runs automated contrast
  checks over the token catalog (text/background and status-color pairs). Metadata-supplied
  themes are linted at publish time with warnings for AA failures.
- T10. Flash/up/down and severity colors are theme tokens (not hardcoded), so colorblind-friendly
  variants are achievable purely as metadata color themes.

## Non-functional notes

- Q5 (WCAG 2.1 AA contrast in all built-in themes; keyboard-visible focus styling is part of the
  token catalog). L3 (theme switch is chrome work; it must not stall the data plane — applied as
  a root-level variable swap, one repaint). Q1 (theme tooling OSI-licensed).

## Metadata/config surface

`themes[]` per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): entries with
`id`, `kind` (`color`/`density`), `mode` (light/dark, color only), and `tokens` map. App may set
default theme ids. The theme pickers and OS-sync flag live in the global settings scope.

## Out of scope

- Per-panel theme overrides (whole-app theming only).
- User-built custom themes via UI (users pick from published themes; authoring is metadata work).
- High-contrast forced-colors mode certification (tracked, not MVP-gating).
