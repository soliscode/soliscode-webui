# ADR-0030: Icons are an OPEN Phosphor set, generated whole rather than drawn by hand

- **Status**: **Accepted** — the contingency below was resolved by measurement (see the amendment),
  and the decision is implemented in #162. The measured trigger *fired* and its premise turned out to
  be **false** — the sprite it named as the fallback saves nothing — so the outcome is not the sprite
  but a lazy chunk, and *The measurement that could overturn this* is kept below as the record of a
  contingency that was written on a wrong assumption rather than as live guidance.
  Design gate: **cleared round 4**, plus a fifth pass on the amendment. Round 1 — the central claim
  was too broad and a third option was missing (which changed the decision from a webfont to this).
  Round 2 — the sprite's unknown-name behaviour was over-claimed. Round 3 — a leftover sentence
  contradicted that correction. Amendment — the ordering invariant had to be enforced and tested
  rather than observed, and the emitted chunk measured. All folded in.
- **Issue**: #162
- **Reverses**: the "deliberately **no** icon-library dependency — named icons are small inline SVGs"
  decision recorded in `client/packages/components/src/icon-registry.tsx`
- **Relates**: ADR-0026 / #141 (`{asset}` refs — the custom-icon escape hatch this keeps),
  ADR-0025 / #140 (the CSP this must not need to change), #157 / #158
  (`metadataVersion` 1.10 requires an `icon` on a `row-inline` action — an icon-only affordance with
  no glyph has no identity), ADR-0019 / ADR-0029 (the actions framework that names icons)
- **Date**: 2026-09-02

## Context

`IconRef` is `string | { asset: string }`. A string resolves through a **closed** registry of 20
hand-authored named glyphs, plus an `unknown` fallback path; `{ asset }` is a same-origin URL
rendered as an `<img>` (ADR-0026).

Twenty is the whole vocabulary, for the framework's own chrome and for every application it will ever
serve. **Six of those twenty were drawn in the last week**, each because a feature needed a glyph that
did not exist — #158 added `stop`, `trash`, `refresh`, `play` and `pause` for row affordances, #160
added `pin` for the settings rows. The four bundled applications between them name four
(`close`, `settings`, `stop`, `table`).

That is the shape of the problem, and the counts are only illustrative of it: **every new affordance
is blocked on someone drawing an SVG path**, and an application author cannot name an icon at all
unless the framework has already drawn it.

The MR review of this ADR turned up a live instance while checking its claims. The dialog
presentation switcher maps `window -> 'dialog-window'`, and **`dialog-window` was never registered**
— the registry's own comment says it "joins in slice 4 with the window host", and slice 4 shipped
without it. That button therefore renders the `unknown` placeholder today (#163). A closed registry
does not merely block authors; it lets the framework reference a glyph nobody has drawn, and only a
placeholder on screen says so.

### The requirement

An app author should be able to write `"icon": "rocket"` in metadata and have it render, for any icon
in a large, visually consistent set, **without pre-registration and without a client release**.

Stated precisely, because "open set" invites a stronger reading than is on offer: the guarantee is
**any icon in the shipped Phosphor set**, chosen freely by the author at publish time. An icon
*Phosphor itself adds upstream later* still arrives with a client release, as any dependency bump
does. What ends is the framework curating a 20-icon subset and an author being blocked on us drawing
one.

### The constraint that decides the mechanism

**Metadata is served at runtime and changes through `METADATA_UPDATE` without rebuilding the
client.** The client is built independently of the applications it will serve.

What that rules out is build-time **selection** — deciding *which* icons ship by looking at something
known only at build time:

- per-icon tree-shaken imports (`import { Rocket } from '@phosphor-icons/react'`) — the import list is
  fixed when the client is built;
- a build step that scans bundled app definitions — it cannot see an application published later, or
  a `METADATA_UPDATE` that names a new icon.

It does **not** rule out build-time **generation**. A generated artifact containing the *whole* set is
runtime-complete and satisfies the requirement perfectly well. The distinction matters, and an earlier
draft of this ADR collapsed the two and jumped straight to a font; the design gate caught it.

**The requirement is a runtime-COMPLETE artifact.** Three candidates satisfy that, and they are
compared in *Choosing the deliverable* below: a webfont, a generated complete SVG registry, and a
single complete SVG sprite.

## Choosing the deliverable

All three are runtime-complete. They differ in where the bytes live, what fails when something is
missing, and how many shapes the two renderers have to build.

| | Webfont (`ph ph-x` classes) | **Generated complete SVG registry** | Single complete SVG sprite (`<use>`) |
|---|---|---|---|
| Unknown name | **Renders nothing.** Needs a shipped name list to detect | **Inherent** — the registry holds the set, so it knows | **Renders nothing.** `<use href="#missing">` fails silent; needs a name index, or a synchronous lookup against the injected sprite |
| Renderer seams | One shape (`<i class>`) | Two, but **both already exist** and are built from path data | One shape (`<svg><use>`) |
| Failure mode | Font blocked/uncached → invisible glyph | None beyond a JS bundle that already had to load | Sprite not yet injected → icons pop in |
| a11y | PUA/pseudo-content hazard, managed by `aria-hidden` | None | None |
| Rendering | Text: subject to font smoothing | Vector | Vector |
| Cost | one woff2 + a name list | whole set as JS strings, **in the main bundle, parsed as JS** | whole set as XML, cached separately from JS |
| Licence | MIT | MIT | MIT |

## Decision

1. **Standardize on Phosphor**, regular weight, MIT.
2. **Deliver it as a generated complete SVG registry** — the same `name -> path` shape the registry
   already has, generated from `@phosphor-icons/core` at build time rather than hand-drawn.
3. The 20 existing names become **permanent aliases** onto their Phosphor equivalents, so no
   published document has to change.
4. **`{ asset }` (ADR-0026) remains the custom-icon escape hatch**, unchanged.

### Why the SVG registry over the font

It changes the least. `glyph()` and `domGlyph()` already build from path data and keep working
untouched; the `unknown` fallback stays *inherent* rather than needing a 1,500-entry name list
shipped to reconstruct a property we already have; and none of the font failure modes arrive — no
tofu on a blocked font, no private-use codepoints near assistive tech, no font smoothing on a
16px glyph. It is the option that adds a capability without adding a mechanism.

### The measurement that could overturn this

The one place the font wins is bytes: a woff2 plus a name list, against ~1,500 path strings **in the
main JS bundle**, parsed as JavaScript on a shell that already loads AntD and ECharts. Estimates put
these within the same order of magnitude, which is exactly the range where estimating is not good
enough.

**So this decision is contingent on a measurement, taken before the implementation slice:** the
compressed transfer size and the parse cost of the complete registry. If the registry adds more than
~150 KB compressed to the initial bundle, or measurably delays interactive (L7's < 3 s budget), the
fallback is the **sprite**, not the font — it keeps the vector properties while moving the bytes out
of the JS bundle, at the cost of one boot-time injection **and of restoring unknown-name detection
explicitly**: `<use href="#missing">` fails silent exactly as the font does, so a sprite build must
also emit a name index, or look the symbol up in the injected sprite before rendering. That cost is
part of the sprite, not a free property of it — the round-2 gate caught this ADR claiming otherwise.
The font is third, and only if both prove unworkable.

Recording it this way rather than picking on instinct: the sizes are guessable and the guess is the
part most likely to be wrong.

## Why the unknown-name signal is load-bearing

The current registry **knows** whether a name exists and renders a deliberate `unknown` placeholder
when it does not — the documented "you referenced an icon that doesn't exist" signal. **The generated
registry keeps that for free, because it holds the set.**

It is a property of holding the set in a form you can interrogate, not of being vector. The sprite
renders nothing for an absent symbol just as the font does, and would have to reconstruct the signal
— a name index, or a synchronous lookup in the injected sprite (see the table). Only the registry
gets it for nothing.

It is worth stating why it is not negotiable. A row-inline affordance is icon-only by design, and
`metadataVersion` 1.10 (#158) *requires* an icon on one precisely because an affordance whose label
is clipped has no identity. An affordance whose glyph silently renders **nothing** is the same defect
in a worse form: present, focusable and blank. A CSS-class font has no notion of an unknown name —
`.ph-nonexistent` matches no rule — so the font option would have had to ship a ~1,500-entry name
list purely to reconstruct a property the registry has inherently. That cost, and the fact that it
is reconstructing something we already own, is part of why the font is not the choice.

## Consequences

**The two renderers are unchanged.** `glyph()` (React) and `domGlyph()` (imperative DOM) already
build from path data; only the source of the paths changes. That is the whole reason this option is
cheap — it adds a capability without adding a mechanism.

**Accessibility is already handled, and must stay handled.** The glyph carries `aria-hidden="true"`
and the *control* carries the accessible name — the invariant everywhere, with tests asserting it for
the settings Reset and Pin buttons since #160. Any new icon surface must keep it.

**Bundle.** The whole set replaces 20 inline paths. This is the one real cost and the subject of
*The measurement that could overturn this* — and the amendment below changes where those bytes
land: **not** in the main JS bundle, but in a chunk awaited during interpretation.

**A name is a lookup key, never markup.** Metadata-derived strings are used to *look up* a path in a
`Map` and nothing else. This is worth stating because the font option would have interpolated the
same untrusted string into `class="ph ph-${name}"`, where a name containing whitespace injects
arbitrary classes — the design gate flagged it, and it is the same class of defect ADR-0026 exists to
prevent for `{asset}`. Choosing the registry removes the sink rather than guarding it; **if the
measurement ever forces the font, validating against the name set before constructing the class is
mandatory, not advisory.**

**`registerIcon` does not survive as a public extension point.** It registers a React element with no
path, so it has no DOM twin and already degrades to the fallback in the grid — a React-only escape
hatch that reproduces, in the extension API, exactly the split this ADR removes from the built-ins.
The renderer-pair form it should have been, `registerIconPath`, **already exists beside it**.

Retiring it costs little: both functions are exported from `@soliscode/components` and **neither has
a production caller**; the only callers are the registry's own tests, which exercise the
two-renderer parity contract. (An earlier draft claimed "no caller anywhere", asserted as checked —
the grep that "checked" it excluded paths matching `icon-registry`, which is the file the tests are
named after. The MR review caught it.) Applications extend the set through `{ asset }` (ADR-0026),
which works in both renderers; anything internal supplies a path.

**Server validation is unchanged.** `MetadataValidator` checks that `icon` is *present and
well-shaped*, never that the name exists — so widening the set is not a validation regression, and
1.10's row-inline requirement continues to work. Publish-time validation of icon *names* is
deliberately not adopted: it would put the Phosphor name list in the server too, creating a second
writer of a rule that has exactly one authority. A bad name is caught at render, by the `unknown`
placeholder.

**CSP.** No change under the chosen option — no font, no new origin. (`font-src 'self'` already
existed, which is why the font looked cheaper than it was.)

**No `metadataVersion` bump.** The contract — `icon` is a name or an asset ref — does not change;
only the set of accepted names widens, and widening is additive. Existing documents stay valid via
the alias map.

## Alternatives considered

| | Why not |
|---|---|
| Per-icon tree-shaken imports (Lucide, Phosphor React) | Cannot satisfy an open set: the import list is fixed at build time and metadata is served at runtime |
| Build-time scan of app definitions | Same, plus it cannot see an app published after the client, or a `METADATA_UPDATE` |
| Font Awesome 4 | Unmaintained since 2016; smallest modern FA (~600–700) — worst fit for "large selection" |
| Font Awesome 6 Free | Good set, but icons are CC-BY-4.0: not on the license allowlist |
| Per-icon SVG fetch | Asynchronous inside pooled, recycled grid cells on a hot path: an affordance paints empty and fills in later |
| Single complete SVG sprite (`<use>`) | Genuinely viable, and the **named fallback** if the bundle measurement goes against the registry. One boot-time injection rather than per-icon async — the earlier draft wrongly rejected all sprite designs on the per-icon argument |
| Self-hosted webfont | Viable, and third. Needs a name list shipped to reconstruct the unknown-icon signal, interpolates untrusted names into a class attribute, and adds font-specific failure modes (blocked font → invisible glyph, PUA codepoints near assistive tech, smoothing at 16px) |
| Keep drawing paths by hand | The status quo that produced six new glyphs in a week and still cannot serve an author |

## Settled by the round-1 gate

1. **The unknown-icon signal** — moot under the chosen option: the registry holds the set, so it knows.
   The name list was only ever a way to buy back what the font took away.
2. **`registerIcon`** — retired as a public extension point (see *Consequences*). `{ asset }` is the
   author-facing extension, and it works in both renderers.
3. **One weight** is the starting point. `icons: { on, off }` needs no second weight: a toggle names
   two distinct icons, which is what that field is for. Weight stays unexposed until the metadata
   contract deliberately gains it.

## Open questions for round 2

1. **Is the contingent decision recorded acceptably**, or should the measurement be taken first and the
   ADR state a single unconditional choice? The measurement is cheap; the reason for deciding now is
   that the direction (generated, whole-set, vector) is stable across all three deliverables and only
   the packaging is in doubt.
2. **Should `registerIconPath` be retired too?** With the whole set generated, a runtime path
   registration has no obvious remaining user either, and an unused extension point is a liability —
   but removing both leaves `{ asset }` as the only extension, which is a narrower story than the one
   this codebase has today.

   **Resolved in implementation: kept.** The liability argument applied to `registerIcon` because it
   was *broken*, not merely unused — it worked on one renderer out of two. `registerIconPath` works
   on both, is one function, and is the only in-process way to add a glyph without serving a file.
   It also acquired a real meaning under the lazy chunk that it did not have before: a registered
   path **outranks** the generated set for the same name, which is the one live precedence rule the
   loader has (and the only one its don't-overwrite guard can be caught failing by — the alias
   precedence it appears to protect is unfalsifiable, since the generator refuses to build a
   shadowing alias).

## Amendment (2026-09-02): the measurement, and what it changed

The contingency above said: if the generated registry exceeds ~150 KB compressed, switch to the
sprite. **The trigger fires and the premise is wrong**, so the amendment is not the switch.

Measured against `@phosphor-icons/core@2.1.1` regular — 1,512 icons — built into the demo shell:

| | baseline | with the full set | delta |
| --- | ---: | ---: | ---: |
| `shell.js` gzip | 1,009 K | 1,196 K | **+186 K** (+18.5%) |
| `shell.js` brotli | 636 K | 784 K | **+148 K** (+23.3%) |
| compile + eval of the registry | — | — | **~4.5 ms** (median of 7) |

And the alternative it was supposed to fall back to:

| sprite, as a separate file | 704 K raw | **189 K gzip** | **149 K brotli** |
| --- | --- | --- | --- |

**The sprite saves nothing.** Within 2% of the registry on both codecs, because the bytes are the
icon paths, not the container. Switching would buy an extra request, an injection-ordering problem,
and the obligation to rebuild unknown-name detection — for zero bytes. The threshold was written as
though the sprite were cheaper; it is not, and a trigger whose premise is false should not be
obeyed mechanically.

The second trigger — a measurable hit to L7's < 3 s interactive budget — **does not fire**. ~4.5 ms
is noise.

### Two structural results, both favourable

- **Every one of the 1,512 regular icons is a single `<path>`** — no multi-path icons, no `circle`,
  `rect`, `line` or `polygon`. The existing `name -> path` registry shape fits exactly, so `glyph()`
  and `domGlyph()` need no change beyond their source of data. This was the largest unknown.
- **The viewBox is `0 0 256 256`**, where `glyph()` hardcodes `0 0 24 24`. One constant, and nothing
  else depends on it — `registerIconPath` has no production caller, so no external path is stranded
  at the old scale.

### What actually changes

Neither container is the lever. The lever is whether the whole set sits in the **initial** payload,
and it does not have to:

**The built-in glyphs stay in the main bundle; the complete Phosphor set becomes a separate chunk,
awaited once during metadata interpretation.**

This is still runtime-complete — no build-time selection, and `METADATA_UPDATE` may name anything —
while the initial bundle is unchanged. It is safe against the seam the sprite was rejected for,
because the ordering is known rather than hoped for: the shell renders its own chrome before
connecting (L7), and those icons are the built-ins; metadata-named icons cannot render before the
metadata arrives, which is exactly when the chunk is awaited. Nothing renders an icon it has to wait
for.

Unknown-name detection stays inherent — it is the same interrogable registry, loaded later.

**The ordering is an invariant, not an observation, and implementation must enforce it:** every route
into metadata-backed UI awaits *interpreted* metadata, and interpretation awaits the chunk. It is not
enough that the happy path happens to order correctly. The gate named the ways it breaks, and one of
them is live here — **metadata is ETag-cached**, so a restored copy can be interpreted at boot with
no network wait at all, which is exactly the path most likely to render before a chunk resolves. A
speculative render path, or any synchronous `resolveIcon` call outside the interpreted-metadata flow,
breaks it the same way.

So the chunk is awaited **inside** interpretation, on every route into it including the cached one —
and that is the property to test, not to assume. An icon that renders as the `unknown` placeholder
for one frame and then corrects itself is the failure this must not ship, because it looks exactly
like a mistyped name.

### The emitted chunk, measured (2026-09-02)

The figures above are for the set **embedded** in the shell bundle. The lazy chunk is a different
artifact — its own module wrapper, compressed on its own rather than inside a 3.3 MB stream — so it
was measured for real before the implementation landed, as required.

Demo shell, production build, against `main` at the same commit:

| `client/apps/demo/dist/assets/` | raw | gzip | brotli |
| --- | ---: | ---: | ---: |
| `shell.js`, baseline (`main`) | 3,308,931 | 1,031,118 | 651,140 |
| `shell.js`, with the open set | 3,321,918 | 1,035,394 | 652,749 |
| **delta to the initial payload** | **+12,987** | **+4,276** | **+1,609** |
| `icons-all-*.js` (deferred) | 641,838 | 187,663 | 151,202 |

Two things to read off it.

**The chunk is what the amendment predicted**: 187.7 K gzip against the +186 K in-bundle delta, and
151.2 K brotli against +148 K — within ~1% on both. The bytes are the icon paths; the container
never mattered, which is the same result the sprite comparison gave.

**The initial payload is effectively unchanged**: +4.3 K gzip, and none of it is the icon set. It is
the 22 built-in aliases now carrying Phosphor's paths, which are longer than the hand-drawn 24×24
ones they replace, plus the loader. The whole 187 K moved off the boot path.

(The baseline here is 1,031 K, where the amendment's table above says 1,009 K. `main` moved between
the two measurements. The **deltas** are the comparable quantity, not the absolutes — which is why
each measurement is taken against the `main` it is actually being merged into.)

### Status

The measurement resolves the contingency: **not the sprite**. The lazy-chunk shape above replaces it
as the delivery decision, through the design gate (2026-09-02: two findings — the ordering invariant
must be enforced and tested rather than observed, and the emitted chunk must be measured — both
folded in above).

Both gate findings are discharged by the implementation:

- **The chunk is measured**, immediately above.
- **The ordering is enforced by shape rather than observed.** `interpret` is `async` and awaits the
  chunk; the pure parser it wraps, `parseAppModel`, is not exported from `@soliscode/app-shell`. No
  application can obtain an `AppModel` — and therefore render any icon named in one — without having
  awaited the load, on **every** route into interpretation including the ETag-cached one. Pinned by
  `client/packages/app-shell/src/icon-ordering.test.ts`, which fails if the await is removed.
