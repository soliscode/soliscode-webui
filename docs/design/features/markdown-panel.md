# Core view type: `markdown` (the Markdown or text panel)

**Phase:** first public release (#279, doc 16 G1/G4). **Type:** core, declared on the panel contract
([ADR-0052](../decisions/adr-0052-declared-core-view-types.md)): it is written on
`@soliscode/panel-sdk`'s `PanelContext` only, under `app-shell/src/core-panels/`, and an application
uses it from metadata alone. **metadataVersion:** 1.33. **Decisions:**
[ADR-0054](../decisions/adr-0054-markdown-rendering.md) (markdown-it's token stream; the asset-ref rule's
leaf; a lazily loaded core mount).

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
consume works as for a pack view, which is how a panel shows the selected row's text; `params` are
refused, as for any pack view (ADR-0045 D5).

## Behaviour

**M1. Which row.** The panel shows the window's only row (`window: 1`).
- With `time` bound, the window is the newest row by `time`.
- With `time` unbound the subscription carries no sort (as for `kpi`, T1): bind a one-row table, a
  scoped one (a `resubscribe` consume on the row's key), or bind `time`.
- No row, an absent value, or an empty string: the panel shows *No content* in the secondary text
  colour.
- A `resubscribe` consume scopes the window once a link context arrives. Before one arrives (or after
  `onUnlink: "clear"`), the subscription is unscoped, as for any linked chart or pack view (ADR-0050):
  the panel shows the unscoped window's row. A declared view takes no `params`, so it has no "nothing
  selected" state; an option that waits for a context is a follow-up (#363).

**M2. Format.** `format: "text"` writes the string with `textContent` in a `white-space: pre-wrap`
block. `format: "markdown"` parses it with **markdown-it** (`html: false`, `linkify: false`,
`typographer: false`) and builds the DOM from its **token stream** (M3). markdown-it's HTML renderer is
never called, and no string is ever parsed as HTML: there is no HTML sink in the panel, so the lint
gates (doc 09 *Client static analysis*) apply unchanged.

**M3. The token-to-DOM map is an allowlist.** Each token type the panel renders maps to one element
made with `document.createElement`. Text is written with `textContent` (a `Text` node). Attributes are
never copied from a token: the panel reads exactly `href` and `title` (links), `src` and `title`
(images), and a table cell's alignment, each through the rule below. An image's description is **not**
its token's `alt` attribute, which `parse()` leaves empty (markdown-it's renderer fills it in), nor
its `content`, which is the raw Markdown source: it is
the plain text of the image token's children, nested images included, walked without recursion. A token type not in the map
renders its text content only.

| Tokens | Element |
|---|---|
| `paragraph`, `heading` (h1–h6), `blockquote`, `bullet_list`, `ordered_list` (its `start`, an integer), `list_item`, `hr` | the same-named element |
| `table`, `thead`, `tbody`, `tr`, `th`, `td` | the same. markdown-it marks an aligned cell with a `style` attribute of exactly `text-align:left`, `text-align:center` or `text-align:right`; the panel matches those three strings and sets `style.textAlign` through the CSSOM. Any other value is ignored |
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
navigates the application away. A relative `#frag` or `?q` passes `isSafeAssetRef`, so it opens the
application at that URL in a new tab, which is harmless. `href` is assigned as a property (`a.href =`)
after the rule, never through `setAttribute` (ADR-0054 D1). Any other link (`http:`, `javascript:`, `data:`, `mailto:`, `//host`)
renders as its link text with no anchor. markdown-it's own `validateLink` runs first and is not relied
on: the panel's rule is the gate. A destination `validateLink` refuses (`javascript:`, `vbscript:`,
`file:`, a non-image `data:`) never becomes a link token: markdown-it leaves the whole construct,
`[label](javascript:…)`, as literal text, and the panel shows that text. The label-only fallback applies
to a link token the panel's rule refuses (`http:`, `mailto:`, `//host`).

**M5. Images.** An image's `src` is used only if `isSafeAssetRef` accepts it (ADR-0026: a same-origin
relative path; `img-src 'self'`, ADR-0025, is the runtime backstop). It is an `img` with its description (M3) as `alt`,
`loading="lazy"`, `referrerPolicy="no-referrer"` and `max-width: 100%`, its `src` assigned as a property
after the rule. Any other image token renders as its description; an image `validateLink` refuses
stays literal text, as for a link (M4).

**The trust model is not ADR-0026's.** There, a bad ref needs publish rights. Here anyone who can write
the bound column can make every viewer's browser issue same-origin `GET`s when the panel paints. That
is bounded: same-origin only, and the SWP design has no ambient cookie authority (doc 09 *CSRF*), so a
`GET` carries no credential the server honours.

**M6. Bounds.** The content is untrusted input from a data source, and the panel parses it on the main
thread, so its cost is bounded:
- **Size**: in both formats, the first **64 KiB** (65,536 UTF-16 code units, cut back to a code point
  boundary) is rendered; a longer value shows a final line *Content truncated (over 64 KiB)*.
- **Elements**: the builder creates at most **16,384** elements. At the cap it stops and shows the same
  final line (*Content truncated*). A 64 KiB document can otherwise produce ~100,000 elements (measured: a
  table header then one-character rows gives 97,000–103,000 at header widths of 16 to 1,024 columns), and building that many in a browser takes hundreds of milliseconds.
- **Block nesting**: markdown-it's `maxNesting` (100) stops block recursion.
- **Inline and element depth**: the DOM builder walks the flat token stream with an explicit stack (no
  recursion), and stops opening elements below a depth of **32**: deeper open and close tokens are
  skipped and their text lands in the deepest element. `***…a…***` (inline nesting markdown-it does not
  bound) cannot build a 16,000-deep DOM.
- **Reparse only on change**: a paint whose content string and `format` equal the last paint's keeps
  the DOM (a streaming row re-sent unchanged costs a string compare).
- **Rebuild rate**: a changed string rebuilds at most every **250 ms**. A change inside that interval
  schedules one trailing rebuild with the latest string (`dispose` clears it, and one that falls
  while the panel is hidden does not paint); `PanelStore` paints at frame rate, so without
  this a value changing every frame would rebuild every frame.

*Measured* (2026-11-18, Node 24, markdown-it 14.3.3, the hostile corpus in the scratchpad probe, each
case at 64 KiB and 256 KiB): nested `>`, nested `- `, nested emphasis (runs and spread), `[`×n then
`]`×n, unclosed links and images, `[*` link/emphasis nesting, mixed delimiters, backtick runs, long
and wide tables, 15,000 reference definitions, entity, `<` and backslash floods. Worst at 256 KiB:
78 ms (`[`/`]`), 112 ms at 512 KiB (`[*`); every case linear; block level capped at 100. **The rejected
alternative**, `mdast-util-from-markdown` 2.1.0 + GFM: nested `- ` at 16 KiB took 4.8 s and overflowed
the stack, nested emphasis at 32 KiB 7.0 s and overflowed, spread emphasis at 16 KiB 1.0 s. The
hostile corpus becomes a unit test (*Tests*).

**M7. Theme.** Links use `--sc-color-primary`, *No content* and the truncation line
`--sc-color-text-secondary`, inline code and code blocks a `--sc-color-bg-elevated` background, table
borders and the blockquote bar `--sc-color-border` (each a token of `theme/src/built-in-themes.ts`). A
token that is empty or refused falls back to `currentColor` for a foreground or border, and to
`transparent` for the code background (the text colour there would hide the code). Each token value is used only if the browser parses it as a colour
(`CSS.supports`) and is assigned through the CSSOM, never written into markup (as `kpi` T4). A theme
change repaints the colours, not the content.

**M8. Layout.** The panel scrolls vertically (`overflow: auto`); a wide table or code block scrolls
horizontally inside its own box. Headings are scaled down for a panel (h1 1.4em to h6 1em).

**M9. Accessibility.** The root is a `role="document"` region named by `ctx.regionLabel`. Links are
ordinary focusable anchors; an image without alt text gets `alt=""`. A rebuild that replaces a focused
link puts focus back on the link at the same position if its `href` is unchanged, so a changing row does
not throw a keyboard user out of the panel.

**M10. Visibility, problems, disposal.** While hidden the panel does not paint; it paints once on being
shown. A paint that throws reports one problem (`ctx.reportProblem`) and the panel stops painting. An
unbound or mistyped slot is the shell's problem state (ADR-0045 D8). `dispose` removes every listener
and the panel's DOM.

**M11. Loading.** markdown-it and its dependencies (124 KB minified as markdown-it's own `dist` build:
`du -h node_modules/markdown-it/dist/markdown-it.min.js`) are loaded only when a markdown panel first
mounts: `withCorePanels`' loader imports the mount dynamically (ADR-0054 D3), so an application with no
markdown panel does not fetch it. While it loads the panel shows *Loading…*. A failed import shows the
problem *The Markdown panel did not load.* with the error as detail; the loader is called again on the
next mount or the next SUBSCRIBED of the view (whether the browser then refetches a module whose fetch
failed is its module map's choice).

## Where the shared rule lives, and the dependency

ADR-0054: `isSafeAssetRef` moves unchanged to `@soliscode/theme`, exported as the subpath
`@soliscode/theme/asset-ref`; `components` re-exports it and the SDK exports it. markdown-it 14.3.3 is
bundled into app-shell (not a shared module), and the `core-panels` arch rule admits it. Neither changes
what a pack could do: an out-of-repo pack may bundle the same parser.

## Touch points

The ADR-0052 path needs no new mechanism; these lists name the declared core types and must gain
`markdown`:
- the fixture `metadata/vectors/view-types/core-view-types.json` and both copies (`DeclaredCoreTypes`'
  resource, `core-view-types.ts`), and the loader map (ADR-0054 D3);
- `DeclaredCoreTypes.NAMES` (Java) and `DECLARED_CORE_NAMES` (`panel-sdk/src/declaration.ts`);
- `KNOWN_METADATA_VERSIONS` (`MetadataValidator.java`) and the advisory schema's version list
  (`app-schema/src/describe.ts`), plus its corpus test document;
- the pack template's core-type list (`tools/pack-template/verify.sh`), which only that gate checks;
- `.dependency-cruiser.cjs` (`core-panels-use-only-the-public-contract` admits `markdown-it`);
- the subpath (ADR-0054 D2): `theme`'s second lib entry (`vite.config.ts`) and its
  `exports["./asset-ref"]`, and `'@soliscode/theme/asset-ref'` in the `external` lists of
  `components`, `panel-sdk` and `app-shell` (Rolldown matches an external by exact id, so a missing one
  bundles a private copy of the rule), plus a knip entry if knip needs one.

## Tests

- **Unit, the model** (`core-panels/markdown-model.ts`, pure): M1 row choice, no row, empty string; M4
  each link class (https upper-case scheme, `http:`, `javascript:`, `JaVaScRiPt:`, `data:`, `//host`,
  `/\host`, a TAB inside `https:`, `https://` with no host, relative, `#frag` and `?q` accepted); M5 each
  image class; M6 the truncation boundary (a surrogate pair at 65,535).
- **Property, the URL rules**: a generated corpus of destinations (schemes and their case and entity
  forms, C0 and whitespace codepoints at every position, `\`, `/`, `%2F`, fullwidth solidus, userinfo,
  empty and missing hosts), each in inline, reference, autolink and image form, through markdown-it with
  the production options and the rules, **asserted per branch**, against an `https:` base: an `href`
  that `isSafeAssetRef` admits, and every admitted `src`, resolves (`new URL(x, base)`) to the base's
  origin; an `href` admitted by the `https:` branch starts with `https://` (any case) and resolves to
  `https:` with a host. (One combined "resolves to `https:` or the base origin" assertion would pass
  `//other.example/x` against an `https:` base.) A mutation that lets `//` through the relative branch
  fails it.
- **Unit, the parser's own refusals**: `[label](javascript:x)` and `![label](data:text/plain,x)` render
  as their full literal text; `[label](http://x)` renders as `label` with no anchor; an image's
  description comes from its children (accepted: the `alt`; refused: the text).
- **Unit, the mount** (fake `PanelContext`, jsdom, app-shell's test environment): M2 `<script>`, `<img onerror>` and an
  `<a href=javascript:>` in the content land as text in both formats, and the DOM has no `script`,
  no attribute the builder does not set, and no style property beyond the builder's fixed styles and a
  cell's `text-align`; M3 every mapped token type,
  `ordered_list` start, cell alignment, an unmapped token's text; M4 `target`/`rel`; M6 the depth cap
  (`'*'.repeat(n) + 'a' + '*'.repeat(n)`, n = 32,768, a token nesting of 16,385, builds no element
  deeper than 32), the element cap and its notice, the reparse skip and the 250 ms trailing rebuild (fake
  timers); M7 a refused colour token; M10 hidden, shown,
  throw-once, dispose; M11 a rejecting loader gives the problem, and the next mount retries it.
- **Hostile corpus**: every M6 case at 64 KiB **parses linearly**, asserted against itself: at 64 KiB
  it costs under 10× the same case at 16 KiB, each the minimum of three parses taken in turn, in the
  thread's **CPU time** (linear is about 4×; the measured worst on a machine at load averages up to 149 is 5.0×;
  a quadratic parse is 16×, and a mutation that re-parses every 1 KiB prefix failed 18 or 19 of the 21).
  Elapsed time is not used, as a ratio or as a budget: a thread waiting for a core is charged for the
  wait, so under load the ratio of median elapsed times reached 27× on a linear parse (#400), and a
  coverage-instrumented pool ran a 25 ms parse in 734 ms. The **build** is asserted structurally, not timed:
  at most 16,384 elements, depth ≤ 32 below the panel's root.
- **Shared vectors**: `packs/views.json` (`markdown` at 1.21, 1.32 and 1.33, every refusal listed under
  *Publish*), `link-unlink/cases.json` (`keep` refused), `packs/declarations.json` (`markdown` is a
  reserved pack id), `view-types/core-view-types.json` (both copies), `assets/asset-refs.json` (its test, `asset-ref.vectors.test.ts`, moves to
  `theme`; the fixture stays).
- **e2e**: the demo-system application gains a Markdown panel linked to the selected process, over a
  virtual table over `processes` whose `derive` builds Markdown with CEL string `+` from stable fields
  (`name`, `user`, `string(pid)`; not `cpuPercent`, which changes every sample); a spec reads the
  heading and a code span, and checks that selecting a different process (chosen by pid, so a re-sort
cannot skip the check) replaces the text. A process name may
  contain Markdown punctuation; the assertions read text, not structure, for it.

## Not in this release

- Content written in the application definition (a view type with no data feed).
- Raw HTML, syntax highlighting, task-list checkboxes, footnotes, math, autolinked bare URLs.
- PDF (a separate panel type: PDF.js, its CSP check and how documents are delivered need their own
  design).
- A table-of-contents, in-panel anchor links, or links that navigate the application.
