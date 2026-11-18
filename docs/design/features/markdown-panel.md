# Core view type: `markdown` (the Markdown or text panel)

**Phase:** first public release (#279, doc 16 G1/G4). **Type:** core, declared on the panel contract
([ADR-0052](../decisions/adr-0052-declared-core-view-types.md)): it is written on
`@soliscode/panel-sdk`'s `PanelContext` only, under `app-shell/src/core-panels/`, and an application
uses it from metadata alone. **metadataVersion:** 1.33.

## What it shows

One string column of one row, rendered as Markdown (CommonMark plus GFM tables and strikethrough) or as
plain text. The panel is read-only and keeps no state of its own: every paint is a function of the
window and the options. It selects nothing, emits no link context and sends no command.

**The content is data, not metadata.** It comes from a bound column, so the server never sees it at
publish: every rule below is enforced in the browser, and none can be pinned in Java. (Content written
into the application definition itself would need a view type with no data feed, which the contract
does not have; decided with the product owner, 2026-11-18: a table column, and static text is served
from a small table.)

## Metadata

```json
"view": {
  "type": "markdown",
  "table": "process-notes",
  "bind": { "content": "notes" }
}
```

```json
"view": {
  "type": "markdown",
  "table": "bulletins",
  "bind": { "content": "body", "time": "publishedAt" },
  "config": { "format": "text" }
}
```

The declaration (`since: "1.33"`; both runtime copies are pinned to
`metadata/vectors/view-types/core-view-types.json`, ADR-0052 D2):

```json
{
  "name": "markdown",
  "title": "Markdown",
  "data": { "mode": "rows", "window": 1, "sort": { "slot": "time", "dir": "desc" } },
  "slots": {
    "content": { "types": ["string"], "required": true },
    "time":    { "types": ["timestamp", "int64"], "required": false }
  },
  "options": [
    { "id": "format", "type": "enum", "values": ["markdown", "text"], "default": "markdown", "title": "How the content is rendered" }
  ]
}
```

**Publish** applies the pack-view rules to it, exactly as for `kpi` (ADR-0052 D3; kpi-tile.md
*Publish*): `table` required, `content` bound, bound columns exist with an accepted type, `config` keys
are options with valid values. It refuses `commands`, a `highlight` consume, `onUnlink: "keep"`, any
`linking.emits` rule, any `settingDefaults`, and the type below 1.33 with one error. A `resubscribe`
consume works as for a pack view, which is how a panel shows the selected row's text.

## Behaviour

**M1. Which row.** The panel shows the window's only row (`window: 1`).
- With `time` bound, the window is the newest row by `time`.
- With `time` unbound the subscription carries no sort (as for `kpi`, T1): bind a one-row table, a
  scoped one (a `resubscribe` consume on the row's key), or bind `time`.
- No row, or an absent value: the panel shows *No content* in the secondary text colour.

**M2. Format.** `format: "text"` writes the string with `textContent` in a `white-space: pre-wrap`
block. `format: "markdown"` parses it with **markdown-it** (`html: false`, `linkify: false`,
`typographer: false`) and builds the DOM from its **token stream** (M3). markdown-it's HTML renderer is
never called, and no string is ever parsed as HTML: there is no HTML sink in the panel, so the lint
gates (doc 09 *Client static analysis*) apply unchanged.

**M3. The token-to-DOM map is an allowlist.** Each token type the panel renders maps to one element
made with `document.createElement`. Text is written with `textContent` (a `Text` node). Attributes are
never copied from a token: the panel reads exactly `href` and `title` (links), `src`, `alt` and `title`
(images), and a table cell's alignment, each through the rule below. A token type not in the map
renders its text content only.

| Tokens | Element |
|---|---|
| `paragraph`, `heading` (h1–h6), `blockquote`, `bullet_list`, `ordered_list` (its `start`, an integer), `list_item`, `hr` | the same-named element |
| `table`, `thead`, `tbody`, `tr`, `th`, `td` | the same, with `text-align` from the cell's alignment if it is `left`, `center` or `right`, set through the CSSOM |
| `em`, `strong`, `s` (strikethrough), `code_inline` | `em`, `strong`, `s`, `code` |
| `fence`, `code_block` | `pre > code`, text only (no highlighting; the info string is ignored) |
| `softbreak`, `hardbreak` | a space, `br` |
| `link` | M4 |
| `image` | M5 |
| `html_block`, `html_inline` | cannot occur (`html: false` makes raw HTML literal text); text only if they did |

**M4. Links.** A link's `href` (as markdown-it normalised it, which is the string the browser would
see) is used only if it is:
- **`https:` absolute**: it contains no codepoint ≤ U+0020, no U+007F and no `\` (the ADR-0026 reasons:
  browsers strip TAB/LF/CR before parsing, and read `\` as `/`), starts with `https://` (ASCII
  case-insensitive), and `new URL(href)` gives protocol `https:` and a non-empty host; or
- **a same-origin relative path**: ADR-0026's `isSafeAssetRef`, the same function the icons use.

A usable link is an `a` with `target="_blank"` and `rel="noopener noreferrer"`: following one never
navigates the application away. Any other link (`http:`, `javascript:`, `data:`, `mailto:`, `//host`)
renders as its link text with no anchor. markdown-it's own `validateLink` runs first and is not relied
on: the panel's rule is the gate.

**M5. Images.** An image's `src` is used only if `isSafeAssetRef` accepts it (ADR-0026: a same-origin
relative path; `img-src 'self'`, ADR-0025, is the runtime backstop). It is an `img` with its `alt`,
`loading="lazy"`, `referrerPolicy="no-referrer"` and `max-width: 100%`. Any other image renders as its
alt text.

**M6. Bounds.** The content is untrusted input from a data source, and the panel parses it on the main
thread, so its cost is bounded:
- **Size**: the first **64 KiB** (65,536 UTF-16 code units, cut back to a code point boundary) is
  rendered; a longer value shows a final line *Content truncated (over 64 KiB)*. This bounds the DOM:
  a 64 KiB GFM table is ~87,000 tokens.
- **Block nesting**: markdown-it's `maxNesting` (100) stops block recursion.
- **Inline and element depth**: the DOM builder walks the flat token stream with an explicit stack (no
  recursion), and stops opening elements below a depth of **32**: deeper open and close tokens are
  skipped and their text lands in the deepest element. `***…a…***` (inline nesting markdown-it does not
  bound) cannot build a 16,000-deep DOM.
- **Reparse only on change**: a paint whose content string and `format` equal the last paint's keeps
  the DOM (a streaming row re-sent unchanged costs a string compare).

*Measured* (2026-11-18, Node 24, markdown-it 14.3.3, the hostile corpus in the scratchpad probe, each
case at 64 KiB and 256 KiB): nested `>`, nested `- `, nested emphasis (runs and spread), `[`×n then
`]`×n, unclosed links and images, `[*` link/emphasis nesting, mixed delimiters, backtick runs, long
and wide tables, 15,000 reference definitions, entity, `<` and backslash floods. Worst at 256 KiB:
78 ms (`[`/`]`), 112 ms at 512 KiB (`[*`); every case linear; block level capped at 100. **The rejected
alternative**, `mdast-util-from-markdown` 2.1.0 + GFM: nested `- ` at 16 KiB took 4.8 s and overflowed
the stack, nested emphasis at 32 KiB 7.0 s and overflowed, spread emphasis at 16 KiB 1.0 s. The
hostile corpus becomes a unit test with a time budget (*Tests*).

**M7. Theme.** Links use `--sc-color-primary`, *No content* and the truncation line
`--sc-color-text-secondary`, inline code and code blocks a `--sc-color-fill-secondary` background, table
borders `--sc-color-border`. Each token value is used only if the browser parses it as a colour
(`CSS.supports`) and is assigned through the CSSOM, never written into markup (as `kpi` T4). A theme
change repaints the colours, not the content.

**M8. Layout.** The panel scrolls vertically (`overflow: auto`); a wide table or code block scrolls
horizontally inside its own box. Headings are scaled down for a panel (h1 1.4em to h6 1em).

**M9. Accessibility.** The root is a `role="document"` region named by `ctx.regionLabel`. Links are
ordinary focusable anchors; an image without alt text gets `alt=""`.

**M10. Visibility, problems, disposal.** While hidden the panel does not paint; it paints once on being
shown. A paint that throws reports one problem (`ctx.reportProblem`) and the panel stops painting. An
unbound or mistyped slot is the shell's problem state (ADR-0045 D8). `dispose` removes every listener
and the panel's DOM.

**M11. Loading.** markdown-it and its dependencies (~124 KB minified) are loaded only when a markdown
panel first mounts: `withCorePanels`' `load` imports the mount dynamically, so an application with no
markdown panel does not fetch it. A declared core type's `load` already returns a promise (ADR-0052 D4).

## Where the shared rule lives

`isSafeAssetRef` is in `@soliscode/components`, which a core panel may not import
(`core-panels-use-only-the-public-contract`), and `components` may not import the SDK
(`panel-sdk-sits-above-the-core-packages`). It moves, unchanged, to **`@soliscode/theme`**, the
dependency-free package both already depend on. `components` re-exports it (its public API is
unchanged) and the SDK exports it (pack authors get the rule too). Its vector test,
`metadata/vectors/assets/asset-refs.json`, moves with it. The SDK export is a published-surface change,
so `tools/pack-template/verify.sh` runs.

## Dependencies

`markdown-it` 14.3.3 becomes a runtime dependency of `@soliscode/app-shell`, its first third-party
non-peer runtime dependency. Its tree: `argparse` (Python-2.0, used only by markdown-it's CLI),
`entities` (BSD-2-Clause), `linkify-it`, `mdurl`, `punycode.js`, `uc.micro` (MIT). The client licence
check does not exist yet (#283 adds it); #283 must admit these licences or the dependency changes.
`@types/markdown-it` is a dev dependency. The `core-panels` arch rule gains `markdown-it` as an
allowed import.

## Tests

- **Unit, the model** (`core-panels/markdown-model.ts`, pure): M1 row choice and no-row; M4 each link
  class (https upper-case scheme, `http:`, `javascript:`, `JaVaScRiPt:`, `data:`, `//host`, `/\host`,
  a TAB inside `https:`, `https://` with no host, relative, `#frag`, `?q`); M5 each image class; M6 the
  truncation boundary (a surrogate pair at 65,535) and the reparse skip.
- **Unit, the mount** (fake `PanelContext`, happy-dom): M2 `<script>`, `<img onerror>` and an
  `<a href=javascript:>` in the content land as text in both formats, and the DOM has no `script`,
  no `on*` attribute and no `style` attribute other than the panel's own; M3 every mapped token type,
  `ordered_list` start, cell alignment, an unmapped token's text; M4 `target`/`rel`; M6 the depth cap
  (`'*'.repeat(20000)` builds no element deeper than 32); M7 a refused colour token; M10 hidden, shown,
  throw-once, dispose.
- **Hostile corpus with a budget**: every M6 case at 64 KiB parses and builds within 500 ms (≥ 4× the
  measured worst), and its maximum DOM depth is ≤ the cap plus the panel's own wrappers.
- **Shared vectors**: `packs/views.json` (`markdown` at 1.32 and 1.33, every refusal listed under
  *Publish*), `link-unlink/cases.json` (`keep` refused), `packs/declarations.json` (`markdown` is a
  reserved pack id), `view-types/core-view-types.json` (both copies), `assets/asset-refs.json` (now run
  by `theme`).
- **e2e**: the demo-system application gains a Markdown panel linked to the selected process, over a
  virtual table whose derived column builds Markdown from the process's fields; a spec reads the
  heading and a code span, and checks that re-selecting a process replaces the text.

## Not in this release

- Content written in the application definition (a view type with no data feed).
- Raw HTML, syntax highlighting, task-list checkboxes, footnotes, math, autolinked bare URLs.
- PDF (a separate panel type: PDF.js, its CSP check and how documents are delivered need their own
  design).
- A table-of-contents, in-panel anchor links, or links that navigate the application.
