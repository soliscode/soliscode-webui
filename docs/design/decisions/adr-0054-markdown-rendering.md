# ADR-0054 — Markdown from data: markdown-it's token stream, and the asset-ref rule in a leaf

**Status**: Accepted (#279), 2026-11-18. Design gate: the stand-in reviewer, 3 rounds, ALL CLEAR; Codex round 1,
CHANGES REQUESTED (2 Major, 1 Minor, all on markdown-it's token output), fixed and checked by the stand-in
**Issue**: [#279](https://gitlab.com/soliscode/soliscode-webui/-/issues/279) (doc 16 G1/G4: the Markdown panel)
**Feature spec**: [features/markdown-panel.md](../features/markdown-panel.md)

**Amends**
- [ADR-0026](adr-0026-metadata-asset-refs.md) §6: the rule gains its third consumer, and now guards
  **untrusted data** rather than metadata, so it moves to a leaf package, option (d), which §6 named
  "the right answer if this rule ever grows a third consumer" and the answer "if this were a security
  control".
- [ADR-0052](adr-0052-declared-core-view-types.md) D4: a declared core type's mount may be loaded
  lazily, and a load that fails is a problem; the loading message is type-neutral.

## Context

The `markdown` view type renders one string column of a row as Markdown (features/markdown-panel.md).
The string is **data from a data source**: it never passes publish, so whatever renders it is the only
check. Two things the framework does not have are needed: a Markdown parser, and the asset-ref rule
(ADR-0026) somewhere a core panel may import it.

### Facts

1. **No HTML sink exists in the client, and the lint gates refuse one** (doc 09 *Client static
   analysis*: `no-unsanitized`, `no-restricted-properties` on `innerHTML`/`outerHTML`/`srcdoc`,
   `react/no-danger`). Every Markdown library's default output is an HTML string.
2. **Measured parser cost** (spec M6; Node 24, a hostile corpus of nesting, delimiter, bracket, table
   and flood cases at 16–512 KiB): `mdast-util-from-markdown` 2.1.0 + GFM is superlinear in nesting and
   overflows the stack (nested `- ` at 16 KiB: 4.8 s, then `RangeError`; nested emphasis at 32 KiB:
   7.0 s); `markdown-it` 14.3.3 is linear on every case (worst 112 ms at 512 KiB) and caps block nesting
   at `maxNesting` (100).
3. **markdown-it's `parse()` returns a flat token stream** (open/close tokens with a `nesting` of
   +1/−1, inline children) independent of its renderer. `html: false` makes raw HTML literal text.
4. **Where `isSafeAssetRef` can live.** It is in `@soliscode/components`. A core panel may import only
   the SDK and the shared modules (`.dependency-cruiser.cjs` `core-panels-use-only-the-public-contract`);
   `components` may not import the SDK (`panel-sdk-sits-above-the-core-packages`). The packages both
   `components` and `panel-sdk` depend on are `connection` and `theme` (their `package.json`s);
   `settings` also depends on `theme` (`modules/README.md`, `settings --> theme & connection`).
   `theme` is dependency-free (graph: theme = —, `modules/client-packages.md`), and `panel-sdk`'s
   build externalises it (`panel-sdk/vite.config.ts`).
5. **`withCorePanels`' `load` cannot fail today** (`core-view-types.ts`: `Promise.resolve`), and
   `mountPackView` awaits it with only a `finally` (`pack-view.ts` `mountPack`), called as
   `void mountPack()`. A pack's failed import is turned into a problem by the registry (`packs.ts`
   `loadPack`), and memoised.

## Decision

### D1. markdown-it, parse only

`markdown-it` 14.3.3 is a runtime dependency of `@soliscode/app-shell`, created with `html: false`,
`linkify: false`, `typographer: false`. Only `parse()` is called. The DOM is built from the tokens
by an allowlist (spec M3) with `createElement` and `Text` nodes. Attributes are read by name (`href`,
`title`, `src`, `alt`, a cell's alignment), never copied. `href` and `src` are assigned as **properties**
(`a.href = …`, `img.src = …`) after the spec's rules (M4, M5), never through `setAttribute`, which
Semgrep's `swp-html-sink-via-set-attribute` refuses. No string reaches an HTML parser, so fact 1's
gates apply unchanged.

markdown-it is **bundled** into app-shell's build, not externalised: it is not a shared module (packs
do not get it from the shell). An out-of-repo pack may bundle its own copy, so allowing it in the
`core-panels` arch rule does not make the core panel use anything a pack could not (G4 holds). Its
tree (`argparse` Python-2.0, imported only by markdown-it's CLI, `bin/markdown-it.mjs`, so the bundle omits it; `entities`
BSD-2-Clause; `linkify-it`, `mdurl`, `punycode.js`, `uc.micro` MIT) ships inside `dist`, so #283's
client licence check, and the notices `dist` must carry, cover it.

**Rejected**: `mdast-util-from-markdown`/micromark (fact 2); a hand-written parser (an in-house parser
of untrusted input, with no measured advantage over a linear, widely deployed one); any library whose
output is an HTML string plus a sanitiser such as DOMPurify (it would add the first HTML sink and make
the sanitiser's configuration the control).

### D2. The asset-ref rule moves to `@soliscode/theme/asset-ref`

`isSafeAssetRef` moves unchanged to `client/packages/theme/src/asset-ref.ts`, exported as the subpath
**`@soliscode/theme/asset-ref`** (the `@soliscode/settings/values` precedent), so `theme`'s root API
stays the theme engine. Its vector test (`asset-ref.vectors.test.ts`, which reads
`metadata/vectors/assets/asset-refs.json`) moves with it; the fixture does not move.

- `@soliscode/components` re-exports it from its index: its public API is unchanged.
- `@soliscode/panel-sdk` exports it: a pack author gets the rule (a published-surface change, so
  `tools/pack-template/verify.sh` runs).
- `@soliscode/settings` keeps its injected validator (ADR-0026 §6 (b)), which its composition roots
  still wire. The module graph now permits it to import the rule directly; that change, and removing
  the injection option from `SettingsServiceOptions`, is a follow-up, not part of #279.

This is ADR-0026 §6's option (d) with an existing leaf rather than a new package. `theme` is
dependency-free and already a dependency of every consumer (fact 4). A tenth published package, its
build and a module-graph entry, for one predicate before the first npmjs release (#285), costs more than
a subpath. **Rejected**: `connection`, which is the transport and depends on `@bufbuild/protobuf` and `protocol`; a new
`@soliscode/assets` package (above); a second TS copy in the SDK (the duplication #138 is about).

### D3. A declared core type may load lazily; a failed load is a problem

`withCorePanels` maps each declared core type to a **loader** (`() => Promise<MountPanel>`), not a
mount. `kpi`'s loader resolves at once; `markdown`'s is a dynamic `import()` of its mount, so
markdown-it is fetched only when a markdown panel first mounts. `load` turns a rejected loader into
`{ problem: { title: 'The <title> panel did not load.', detail } }`. It is **not memoised**: unlike an
operator-installed pack, a core chunk that failed (deploy skew, a dropped connection) is the
framework's own, so the loader is called again on the next mount or SUBSCRIBED. The check that every declared type has a loader stays
a programming error at module load (tested).

While a declared core type loads, `mountPackView` shows **"Loading…"**, not *"Loading panel pack…"*
(fact 5 and ADR-0052 D4's claim that a declared type never reaches a pack-specific message were both
wrong for this line, which every declared type reaches before its first mount).

## Consequences

- The client renders rich content from untrusted data for the first time. Doc 09 *Browser-side
  considerations* records the rule: no HTML sink; links `https:` or same-origin; images same-origin;
  size and depth bounds. Unlike a metadata asset ref (ADR-0026's threat model: an attacker needs publish
  rights), a data writer can make every viewer's browser issue same-origin `GET`s for images. That is
  bounded by same-origin, and the SWP design has no ambient cookie authority (doc 09 *CSRF*).
- `@soliscode/app-shell` gains its first direct third-party runtime dependency; the published packages' only
  other one is `@bufbuild/protobuf` (`connection`, `protocol`). #283 checks both trees' licences.
- Follow-ups: `settings` imports the rule directly (D2); Semgrep's `swp-unvalidated-url-sink` covers
  imperative `.href`/`.src` writes (today it reads JSX only), so D1's property writes are a lint
  invariant, not only a tested one.
