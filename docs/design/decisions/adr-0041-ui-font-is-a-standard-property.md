# ADR-0041: the UI font is a standard property, not a theme token

**Status**: Accepted
**Issue**: [#225](https://gitlab.com/soliscode/soliscode-webui/-/issues/225)
**Relates to**: [ADR-0017](adr-0017-hierarchical-design-tokens-user-themes.md) (the two-axis partition),
[ADR-0020](adr-0020-two-tier-editable-semantic-palette.md) (the token model)

## Context

A bug report said the dockview panel tabs used a different font from the panel content. Measured with
a probe reading `getComputedStyle(...).fontFamily` in the running shell, it was wider than that:

| surface | computed |
|---|---|
| `html`, `body` | **`Times`** |
| `.sc-panel-tab`, `.dv-default-tab-content`, `.dv-tabs-and-actions-container`, `.dv-groupview` | **`Times`** |
| **`.sc-panel-header`**, **`.sc-view-toolbar`** | **`Times`** |
| `.sc-grid`, `.sc-statusbar` | `system-ui, sans-serif` |
| `.ant-btn` | AntD's `-apple-system, "system-ui", "Segoe UI", …` |

**Nothing set `font-family` on `html` or `body` in any app** — `grep font-family` over
`client/packages/*/src` and `client/apps/*` returned zero declarations — so everything that did not
declare its own inherited the UA serif. `dockview.css` declares no family anywhere either, so the dock
chrome was serif purely by inheritance; this was never a dock-theming gap, and the `--sc-dock-*` →
`--dv-*` bridge was not missing a binding.

The surfaces that looked right each hardcoded the stack: `system-ui, sans-serif` at **eleven sites in
seven files**. `panel-tab.tsx` set `font: 'inherit'` *deliberately*, which is why the tab title was
serif — there was nothing to inherit. A rule asserted in eleven places and established in none.

## Decision

### 1. One constant, written by the engine as a standard CSS property

`UI_FONT_FAMILY` is exported from `@soliscode/theme`, and `ThemeEngine.write(target)` sets
`font-family` on the document root beside `color-scheme` — the precedent from #116 for a standard
property that rides along with the tokens. Both production `applyTo` call sites pass
`document.documentElement.style`: the main window (`app-shell.tsx`) and each detached dialog window
(`dialog-window-shell.tsx`), so both documents are covered on the same recompute path.

Establishing it at the root **is** the whole fix for the dock, the panel header and the view toolbar.
Measured before implementing: setting that one declaration flips every serif surface and leaves the
rest untouched.

### 2. Not a theme token, on either axis

A font family varies by neither colour nor density. ADR-0017's partition — *axes never define the same
token*, rejected at publish/save — forces a token onto exactly one axis, and #134's argument for
putting dock sizing on density rather than in the colour map applies with no axis to land on: it would
be **frozen into every saved user theme** of whichever axis it picked.

Two verified consequences: `mergeTokens` output is unchanged, so the server's bundled
`/theme/token-base-v1.json` needs **no regeneration** and publish validation is untouched (the drift
test pins exactly `mergeTokens(THEME_LIGHT, DENSITY_NORMAL)`); and there is no new `--sc-*` property,
which matters because the server refuses a theme that `var()`s a token absent from that base — a custom
property live at runtime but unknown to publish would have been a two-gate trap.

**So the font is not themeable**, by decision rather than omission. Nothing has asked for it, and a
typography axis is a far larger change (picker, persistence, doc 07 declarability, publish validation).

### 3. The root, not `body`

The engine writes an **inline** declaration on the document root, which beats an author stylesheet
rule. That is what lets a page carry a literal fallback that the engine then supersedes. A
`body { font-family }` rule would beat inheritance from the root and pin the literal forever — the
opposite of a fallback — so every literal goes on `html`.

### 4. Literals stay exactly where the engine cannot reach

This is the design gate's correction: the sweep is not "delete all eleven", it is "delete where the
engine is guaranteed, keep a literal where it is not".

| page | why it keeps a literal |
|---|---|
| `dev-harness/shell.html`, `demo/shell.html` | `applyTo` runs from a **passive effect**, so the first paint has no font from the engine — the same role the colour literals there already play |
| `demo/index.html` | a static page that loads **no script**: no engine will ever run on it |
| `dev-harness/index.html` | mounts a bare `SolisGrid`, no engine |
| `SolisGrid`'s own stylesheet | the package must render on a page with no engine and no body font, which the dev-harness grid page is |

The grid **interpolates the constant** rather than copying the stack, so this is still one definition.
Because it is an element rule it also wins over the root declaration — the correct precedence for a
component embedded in someone else's page.

The four HTML pages cannot import the constant, so `ui-font-drift.test.ts` pins each copy against it,
normalising the two things Prettier owns (it wraps a long stack across lines and converts double quotes
to single). Without that pin this change would leave behind the very shape it fixes.

### 5. AntD is fed from the same constant

`antd-theme.ts` sets `fontFamily: UI_FONT_FAMILY`. AntD's own default is nearly the same list but
spells the first entry `"system-ui"` **quoted** — a quoted name is a family name, not the CSS generic
keyword, so it never resolved the platform UI font and fell through to `-apple-system`/`Segoe UI`.
Feeding it from the constant is what makes the chrome, the grid and every AntD control agree *exactly*
rather than approximately; they resolve to the same face on macOS today and could diverge anywhere
else.

### 6. The stack

AntD's list with `system-ui` **unquoted and first**, and the emoji families kept — they are why a glyph
like U+1F517 renders in colour, which this codebase already reasons about (`panel-tab.tsx` picks a
chain-less glyph to stay monochrome), so dropping them would change emoji rendering inside every AntD
control as a side effect of a font-family change.

### 7. Two surfaces the root declaration cannot reach

Both were found by the MR review and by measurement, not by reasoning, and both are the same species:
a surface outside the CSS cascade from the document root.

**Form controls do not inherit `font-family`.** `<button>`, `<input>`, `<select>` and `<textarea>` fall
back to the UA's own control font — measured as `Arial` — so a root declaration leaves every raw
control in a different font from the text beside it. The framework renders several that do not set
`font: inherit` themselves (the panel-reload banner's button, the catalog items, the restore and pick
buttons), and patching each is the "rule in N places" shape this ADR exists to undo. So the shell
injects **one** rule, `button, input, select, textarea { font-family: inherit }`, once per document,
beside each `applyTo`. `font-family` alone, never the `font:` shorthand, which would also reset the
UA's control sizing; and a bare element selector, so AntD's class-based rules still win.

**Canvas text takes no part in the cascade at all.** ECharts draws its axis, legend, label and tooltip
text onto a canvas, so no CSS can reach it: the derived theme states `textStyle.fontFamily` from the
constant, and the field is **required** on `EChartsTheme` so a future deriver cannot omit it. This one
is invisible to every computed-style check, because there is no element to compute — which is why the
e2e suite was green while the charts were in a foreign font.

### 8. Font size is untouched

`theme-engine.md`'s rejection of binding `--dv-tabs-and-actions-container-font-size` to
`--sc-font-size` stands: tab text is 13px at every density, because compact means less whitespace, not
a smaller UI. This change is family-only.

## Consequences

- **A visible change**: the dock tabs, the panel header and the view toolbar stop being serif. The
  surfaces that already looked right are unchanged — they now inherit the same value they used to
  hardcode.
- Every remaining `font: 'inherit'` in the codebase (`menu-bar.tsx`, `menu-nodes.tsx`,
  `panel-tab.tsx`, `chart-range-control.tsx`) now inherits something deliberate instead of the UA
  default.
- **`font:` shorthands had to become longhand** wherever the family was dropped, because the shorthand
  resets `font-family` and cannot take `inherit` for one component. `panel-tab.tsx`'s `700` and the
  grid's `var(--sc-font-size, 13px)` are what a careless split loses silently; both are pinned by test.
  So is the half nobody thinks about: the shorthand also reset **`font-weight` and `font-style`**, so
  the grid states them explicitly or an embedding host with a bold body would get a bold grid (MR
  review).
- A host that embeds `@soliscode/components` without the ThemeEngine still gets a readable grid, and
  one that embeds the shell gets the framework font on its document root — which it can override with
  any element rule.

## Alternatives considered

- **A `--sc-font-family` token on the density axis.** Three identical copies across the density ladder,
  frozen into every saved user density theme, and a `--sc-*` property the server's token base would not
  know. Rejected for the reasons in §2.
- **A new typography axis.** Honest, and much larger: picker, persistence, doc 07 declarability,
  publish validation. Nothing has asked for a themeable font.
- **Set it only in the app HTML files.** Works, and is forgotten by the next app — the shape ADR-0026's
  #143 lesson warns about. It also would not reach a host that embeds the shell in its own page.
- **Let the grid inherit too.** Cleaner, and it regresses a page that exists in this repo: the
  dev-harness grid page has no stylesheet at all and constructs a `SolisGrid` directly (design gate).
