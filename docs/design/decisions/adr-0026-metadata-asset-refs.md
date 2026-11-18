# ADR-0026: Metadata asset refs are same-origin relative paths, validated by one rule in two languages

- **Status**: Accepted (Codex design gate 2026-08-17: approve-with-changes; the four findings —
  `soundRef` metadata defaults, exact codepoints, the icon-validation table, and a miscited "safe"
  promise — are folded in below). **Amended 2026-08-21** by §6 for #143, itself through the design
  gate (approve-with-changes: the forbidden package edge, two composition roots, widget draft state).
  **Amended 2026-11-18** by ADR-0054 D2 (#279): the rule's third consumer, the Markdown panel, guards
  data rather than metadata, so the TS rule moves to the leaf `@soliscode/theme/asset-ref` (§6's option (d))
- **Issue**: #141; §6 is #143
- **Defines**: the "**safe** `{asset}` ref" that doc 07, ADR-0019 and the actions-framework spec
  already promise in four places and have never specified
- **Relates**: ADR-0025 / #140 (`img-src`/`media-src 'self'` — the runtime backstop that already
  bounds this), #139 (the `swp-unvalidated-url-sink` Semgrep rule whose one live finding this is),
  #138 (the two-gate drift lesson this design is shaped by), ADR-0019 (actions framework, icons)
- **Date**: 2026-08-17

## Context

`IconRef` accepts `{ asset: string }` and `resolveIcon` renders it straight into an `<img>`:

```tsx
// client/packages/components/src/icon-registry.tsx:61
<img src={ref.asset} alt="" aria-hidden="true" ... />
```

`asset` comes from published metadata. The doc comment shows the *HTML-injection* question was
considered ("metadata is **never** injected as raw HTML") — but nothing checks the URL's scheme or
origin. Semgrep's `swp-unvalidated-url-sink` flags it, and it is the only true positive that rule
produces on the tree; the finding currently sits behind a `nosemgrep` directive that names #141 and
says the fix is a choice this ADR has to make.

### The surface is wider than the issue title

#141 is filed against the icon sink. The same defect exists for sounds, and the two should be
settled together or the next audit re-opens half of it:

| Ref | Source | Server validation today | Client sink |
|---|---|---|---|
| `panels[].icon: { asset }` | published metadata | **shape only** (`MetadataValidator:531`) | `<img src>` (`icon-registry.tsx:61`) |
| `actions[].icon: { asset }` | published metadata | **none** — `validateActionList` never inspects `icon`; parsed client-side at `interpreter.ts:1291` | same |
| `sounds[].default` | published metadata | **none at all** — `MetadataValidator` has no `sounds` handling | `fetch()` + `decodeAudioData` (`audio-context-player.ts:73`), `new Audio()` |
| `settings[]` decl of `type: "soundRef"`, its **`default`** | published metadata | none | `new Audio()` (`settings/widgets.tsx:160`) |
| `soundRef` **override value** | settings write (user or scope) | none | same |

Two corrections to the obvious reading of that table, both of which changed this design:

- The server's icon shape-check covers **only `panels[].icon`**. Action icons — the original case
  ADR-0019 introduced — are validated nowhere on the server at all. So "add a URL check next to the
  existing shape check" would have covered one of the two icon sites.
- A `soundRef` **setting declaration's `default` is metadata-supplied**, not user-supplied. It is
  carried raw through `interpreter.ts:501` (`default: s['default']`), and `SettingsService` returns
  it as the effective value when no scope holds an override (`settings-service.ts:318`), where the
  widget previews it with `new Audio(ref)`. A first draft of this ADR deferred everything under the
  word "settings" as user-scope self-harm; that reasoning does not survive contact with this path,
  and the fix is to split the row by **who supplied the value**, not by which subsystem stores it.

`sounds[].default` remains the worst of the published cases: parsed into a `SoundDeclaration`
(`interpreter.ts:994`) with no server-side validation of any kind, not even shape.

### What is already true

Four things constrain the decision more than they first appear:

1. **The spec already promises "safe".** doc 07:155, doc 07:399, ADR-0019:17 and
   `components/frontend/actions-framework.md:32` all say a *safe* `{asset}` ref, and doc 07:399's own
   example is already a relative path (`{ "asset": "icons/x.svg" }`). The word has never been
   defined. This ADR is less a new constraint than the overdue definition of one that shipped in the
   schema unenforced. (doc 07:459 mentions `{asset}` **without** the word — it is not a fifth
   promise, and counting it as one was an error in the draft.)
2. **doc 09 already states the posture**: "Subresource integrity for any CDN-hosted assets
   (**default: self-hosted only**)".
3. **CSP already blocks the exploit.** ADR-0025 shipped `img-src 'self'` and `media-src 'self'`, and
   the WebAudio `fetch()` path is bounded by `connect-src`. A hostile asset URL cannot load today.
   So this is defence-in-depth and a correctness fix, **not a live vulnerability** — which is
   precisely why it should be done properly rather than quickly.
4. **Nothing in the tree uses the feature yet.** No bundled metadata document declares an `asset`
   ref or a `sounds[]` block. Migration cost for even the strictest rule is zero — a freedom that
   will not exist later.

### Severity, stated plainly

Not XSS. `javascript:` in an `<img src>` does not execute in any current browser, and SVG loaded via
`<img>` cannot run script. The real effects of a hostile `asset` are an **arbitrary outbound
request** from every user who renders that icon (IP, User-Agent, timing, and the fact that a given
principal is viewing a given view) and a `data:` URL bypassing any origin expectation for rendered
content. Publishing metadata is role-gated server-side, so exploiting it needs publish rights.

## Decision

### 1. A metadata asset ref is a same-origin relative path

Not "https or relative". Not a configurable origin allowlist. A **relative path**, resolved against
the page origin.

This follows from (2) and (3) above rather than from caution for its own sake: `img-src 'self'`
means a cross-origin asset that passed validation would be **blessed at publish and then blocked at
render** — the validator would certify something guaranteed not to work. Accepting exactly what the
CSP accepts is the only configuration in which the two layers cannot disagree.

It does **not** conflict with the CDN story (ADR-0001, doc 11 §Client assets). A relative path
resolves against the origin serving the page; if that is a CDN, the asset is fetched from the CDN.
Relative-only is CDN-compatible *by construction* — it is absolute cross-origin URLs that are not.

### 2. The rule is syntactic, and deliberately so

The rule is an allowlist of **shapes**, not a URL parse:

- must not be empty;
- must not contain any codepoint in **`U+0000`–`U+0020`** (the C0 controls **and** space) or
  **`U+007F`** — stated as an explicit range, for the reason below;
- must not contain a backslash (`U+005C`);
- must not contain a `:` before the first `/`, `?` or `#` (that is a scheme — `javascript:`,
  `data:`, `blob:`, `https:`, and their mixed-case spellings). The `?` and `#` terminators were
  added in review: a scheme cannot contain either, so a colon after one is ordinary data, and
  stopping only at `/` wrongly rejected `x.svg?t=2026-08-20T12:00:00Z` — an ISO-timestamp
  cache-buster, which is a ref an author would actually write;
- must not begin with `//` (**protocol-relative**: the trap that looks relative and is not);
- may otherwise be a rooted path (`/icons/x.svg`) or a relative one (`icons/x.svg`).

**The codepoint set is written as a range on purpose, and "whitespace" is banned as a term.** A
draft of this ADR said "whitespace, control characters", which is exactly the kind of phrase that
produces two different implementations: **JavaScript's `\s` matches `U+00A0`, `U+2028` and `U+FEFF`;
Java's `\s` is `[ \t\n\x0B\f\r]` and matches none of them.** Two engineers implementing "reject
whitespace" faithfully in the two languages would produce a rule that disagrees with itself — in the
one design whose entire premise is that the two implementations are provably the same. Measured, not
assumed: with base `https://app.example.test/ui/page`, all three of `" //evil.com"`,
`" //evil.com"` and `"﻿//evil.com"` resolve **same-origin** (the browser percent-encodes
them into the path rather than stripping them), so they are ordinary path characters and are
**accepted** — consistently, by both languages, because the rejected set is defined by codepoint.

The C0-and-space range is not tidiness; it is load-bearing for security. Browsers **strip** tab, LF
and CR from URLs before parsing, so `"/\t/evil.com/x.svg"` resolves to `//evil.com/x.svg` — cross-origin,
via a string that a naive protocol-relative check reading only the first two characters would pass.
Likewise a leading space before `//`. The fixture pins these as security cases, not hygiene cases.

The rule as specified above was implemented and attacked over a **generated corpus of 1382 refs** —
schemes × prefixes × bodies, covering encoded slashes and backslashes, uppercase and mixed-case
schemes, `\/` and `/\`, triple slashes, tab/LF/CR/NUL insertion, leading whitespace, Unicode
whitespace and fullwidth lookalikes, and percent-encoded separators — asserting that **every
accepted ref resolves to the page origin**. 57 accepted, 1325 rejected, **0 bypasses**, and the
legitimate shapes (`icons/x.svg`, `./x`, `../x`, `icons/a:b.svg`, query, fragment, non-ASCII and
NBSP path characters) all survive. That corpus becomes the fixture rather than being thrown away.

The temptation is to write `new URL(ref, base)` and compare origins — "defer to the parser that
actually decides", which is exactly the lesson #140 landed on four days of review ago. It does not
transfer here, and it is worth being explicit about why: in #140 the parser that actually decided
was the *same* parser that would later build the value. Here there are two implementations in two
languages, and the parser that actually decides is **the browser's**, which is neither Java's `URI`
nor Node's `URL`. Deferring to Java's `URI` would buy robustness in one implementation at the cost
of the property that matters more — that the two implementations are *provably the same rule*.
#140 round 3 also demonstrated concretely how far apart two URL parsers can be on the awkward
cases; that was one parser against itself.

So: a syntactic rule, specified once, provable identical by fixture. Anything it wrongly **rejects**
is a metadata author's inconvenience with a loud error at publish. Anything it wrongly **accepts**
is still bounded by `img-src`/`media-src 'self'`. The asymmetry is the right way round.

### 3. Three layers, one rule — and a fixture that proves it

One parity gap the fixture structurally cannot express: it is JSON, so every case is a string, and
"what does the rule do with `null`?" has no case. Java's `isSafe(null)` is `false`, so the TS
predicate takes `string | null | undefined` and answers `false` too. Nothing reaches either with a
non-string today — the point is that the two are the same *total* function, not that the path is
live. Where a fixture cannot reach, the parity has to be asserted deliberately.

#138's lesson is that a rule enforced in two places drifts. The answer is not to enforce it in one
place; it is to give it **one definition** and pin the implementations against each other, which is
the mechanism this repo already uses (`metadata/vectors/expr/` pins accept/reject parity between the
TS parser and the Java `webui-expr` port, per CLAUDE.md §Cross-language drift fixtures).

| Layer | Role | Behaviour |
|---|---|---|
| `MetadataValidator` (Java) | **the gate** | publish **fails** with a field-pathed error |
| `resolveIcon` / `createSoundMap` (TS) | **the fail-safe** | ref is **dropped** — icon falls back to the glyph, sound to silence |
| CSP `img-src`/`media-src` (ADR-0025) | **the backstop** | already shipped; blocks the load regardless |

**The fail-safe sits at the sinks, not in the interpreter** — a correction made during
implementation. The draft put it in `interpreter.ts`, on the reasoning that the interpreter already
drops malformed metadata. But `resolveIcon` is *exported API*: an app can call it with a ref that
never passed through the interpreter, and the interpreter is not the last line before the browser
acts. Guarding the sink covers both, and it is the placement that lets the Semgrep suppression say
something true.

**…except where the sink cannot see the rule**, which MR review found is exactly one place. A
`soundRef` declaration's `default` is returned by `SettingsService` as the effective value when no
scope holds an override, and the settings widget plays it with `new Audio()` — but
`@soliscode/settings` does not depend on `@soliscode/components`, so that sink can only import the
rule by adding a package dependency or keeping a second copy of it. *(Amended by ADR-0054 D2: the rule
is now in `@soliscode/theme/asset-ref`, which `settings` may import; the injection stays until the
follow-up.)* Both are worse than the alternative, so this one is checked at the **parse boundary** in `interpreter.ts` instead, where the
value is still metadata and the rule is already in scope.

So the boundary is: **guard at the sink where the sink can see the rule; guard at the parse boundary
where it cannot.** Filtering there rather than in the widget is also what keeps the user-override
carve-out intact — the widget still previews whatever a *user* typed, which is the deferred case.
The default is dropped rather than the declaration: the setting stays renderable and simply unset,
which is what a declaration with no `default` already means.

The client dropping a bad ref is not a second definition of the rule — it is the same rule, from the
same fixture, at the altitude the interpreter already works at (it drops malformed metadata rather
than throwing; `iconRef()` at `interpreter.ts:1117` and the `sounds[]` parse at `:994` already
filter empties). It matters because the client renders metadata from *a* server, not necessarily one
running this validator version.

New fixture: **`metadata/vectors/assets/asset-refs.json`** — accept/reject cases with a reason per
case, run by both the Java validator test and the TS interpreter test. The protocol-relative and
backslash variants are named cases, not incidental ones.

### 4. Scope: both published refs; settings values deferred

The line is **who supplied the value**, not which subsystem stores it.

**In — everything metadata-supplied**: `icon: { asset }` at every site the interpreter parses one
(actions, panels, menu items, pins — the server currently shape-checks only `panels[].icon`, so
`actions[].icon` gains server-side validation for the first time); `sounds[].default`; and the
**`default` of a `settings[]` declaration of `type: "soundRef"`**, which reaches `new Audio()`
through `SettingsService` whenever no scope holds an override.

That last one is the correction the design gate forced. Deferring it would have left the ADR
claiming to close a metadata trust boundary while leaving a metadata-supplied string reaching an
audio sink — the hole the issue was filed about, relocated one subsystem sideways.

**Out, deliberately**: `soundRef` **override values written by a user**. These are not
metadata-supplied: a user-scope override reaches only its own author's browser and is bounded by
`media-src`/`connect-src 'self'` regardless, so the residual risk is a user pointing their own
browser at a URL they could have visited anyway. A scope-level override written by an admin is
closer to publishing and deserves the same predicate, but it lands on the settings-**write** seam
(#109) rather than the metadata seam, and folding another subsystem's write path in would make one
MR two. Follow-up issue, with the residual risk stated here rather than discovered later; the
fixture is reusable there verbatim, which is most of the work.

**Not version-gated.** `validateSettings()` is otherwise gated on `metadataVersion >= 1.1`, and
scoping the asset check the same way looked natural — it would also have been a publishable bypass.
`interpreter.ts` reads `root['settings']` at *every* version, so declaring the setting in a 1.0
document would have sent a hostile `soundRef` default straight to `new Audio()` with the server
raising nothing. Found by probing the version boundary rather than by reading the code, which is the
only way this kind of gap shows up: the check was present, correct, and unreachable.

**Out**: **validating the asset actually exists.** The rule bounds *where* a ref may point, not
whether anything is there. A 404 icon falls back to the glyph, a 404 sound to silence.

**Out**: a configurable cross-origin allowlist. It cannot be built alone — it would have to move in
lockstep with a CSP `img-src` change, or metadata would bless what the browser blocks. Revisit when
a deployment actually needs a CDN-hosted icon, as one change spanning both.

### 6. The deferred case, resolved — `soundRef` values (#143, 2026-08-21)

§4 deferred `soundRef` values written by a user, on the reasoning that a user-scope override is
self-harm while "a scope-level override written by an admin is closer to publishing". **Checking
that reasoning is what this section is for, and half of it was wrong.**

**There is no admin-writes-a-shared-setting path.** Every persisted setting is per-principal:
`SettingsService` (Java) takes the authenticated session's subject on every call, and its own comment
states the invariant — *"a user only ever touches their own settings — the `(subject)` tenancy is
enforced structurally by the repository"*. The `global`/`app`/`panel`/`view` scopes are specificity
**within one user's settings**, not sharing across users. So the case §4 called "closer to
publishing" does not exist.

**And the value reaches almost nothing.** `SoundMap.setOverride` is never called anywhere outside the
sound modules themselves — the per-user override that `notifications-and-sounds.md` T10/T11 specifies
is **not wired**. `app-shell.tsx` seeds the runtime with `model.sounds` and calls
`map.configure(...)`, never `setOverride`. So a `soundRef` value reaches exactly one sink today: the
**preview button in the settings widget**, which the user themselves clicks.

**Therefore this is not a security fix, and the ADR should stop implying it is.** Per-principal, one
self-triggered sink, and `media-src 'self'` blocks a cross-origin sound regardless. Checked against
the surfaces that could carry one user's value to another and found nothing: multi-window sync is
same-user/same-session, notification history carries `event_class` rather than asset refs, and
settings-profile import/export and workspace sharing do not exist yet.

**This conclusion is scoped to the system as it is, and is not durable.** It rests on two things that
are expected to change: that sound overrides are unwired (#145), and that nothing shares settings
between principals. **Recheck this section when either lands** — a wired override moves the value
from a preview button to the notification path, and any profile/workspace sharing reintroduces
exactly the cross-user case §4 wrongly thought already existed. What is left is a
real but ordinary defect: a user who types a cross-origin URL gets **silence and a console CSP
violation**, with nothing telling them why. The fix is worth doing for legibility, not exposure —
and sizing it as a security control would over-build it.

**The seam.** `valueMatchesDeclaration` in `@soliscode/settings` already type-validates every setting
value, and already gates both `set()` and the load-time `revalidateStoredValues()` — so one predicate
there covers new writes *and* values already stored. It is the same shape as every other type's rule.

**The obstacle is layering, again**: `@soliscode/settings` does not depend on `@soliscode/components`,
where `isSafeAssetRef` lived. *(Amended by ADR-0054 D2: the rule is now in `@soliscode/theme/asset-ref`,
which `settings` may import; the injection stays until the follow-up.)* Three ways out, and the choice is the whole decision:

| | |
|---|---|
| **(a) `settings` → `components`** | **Forbidden by the module graph**, not merely heavy: `modules/README.md` lists `settings --> theme & connection` under "anything not listed is forbidden". A draft of this section called it allowable because no *dependency-cruiser* rule catches it — which is true and beside the point. Taking (a) means amending the package contract first, deliberately. |
| **(b) Inject the validator** | `SettingsServiceOptions` already carries an optional `store`; add an optional per-type value validator that the composition roots wire to `isSafeAssetRef`. Layering stays clean. Cost: the rule becomes **configuration**, so a host that forgets it has no check. |
| **(c) A third copy of the predicate** | Rejected outright. Two implementations exist only because they are in two *languages*, reconciled by a fixture; a third in the same language is the duplication #138 is about. |
| **(d) Extract to a leaf package** | A tiny package both `components` and `settings` may depend on buys an unconditional rule with no feature-package edge. Genuinely clean, and the right answer if this rule ever grows a third consumer — but a new workspace package, its build, and a module-graph amendment is more structure than one predicate for one preview button earns today. |

**Recommendation: (b)**, with the two tightenings below. Not because it is safer — (a) and (d) are
strictly safer — but because the guarantee being *configuration rather than an invariant* costs
little when the thing guarded is a preview button the user clicks on their own machine, while (a)
requires amending the package contract and (d) adds a package. If this were a security control the
answer would be (d); it is not, so the cheaper structure wins.

**Tightening 1 — wire BOTH composition roots, and fail closed when unwired.** There are two in
production, not one: `app-shell.tsx:954` and `dialog-window-shell.tsx:112` each construct a
`SettingsService`. "The composition root wires it" was written as if there were a single place to
forget. So: both are wired and both are asserted by tests, **and** an unwired service fails closed
rather than open — if a `soundRef` declaration is registered and no validator was supplied, the
service treats its values as invalid and warns once. That converts "silently unchecked" into a loud
developer-visible error at the moment the gap becomes real, which is the only thing that makes
option (b)'s weakness tolerable.

**Tightening 2 — the widget needs draft state, or the fix breaks typing.** `SoundRefWidget` currently
calls `commit(e.target.value)` on **every keystroke** against a controlled `value` from the service.
Validation in `set()` alone would therefore reject intermediate states and snap the input back
mid-word: typing `https://…` dies at the colon. So the widget holds a local draft, and:

- a **valid** draft commits (and enables Preview);
- an **invalid** draft stays visible with an inline error, commits nothing, and disables Preview;
- **blank** means reset, committing the cleared value rather than an error.

The failure is then legible exactly where the user is typing, which is the entire point of a fix
framed as legibility rather than exposure.

Either way the rule comes from the existing `metadata/vectors/assets/asset-refs.json` — the fixture
is reused, never forked.

**Found while establishing the above, and filed as #145**: the per-user sound override is specified
(T10/T11) and never wired, so setting one has no effect at all today. That is a larger functional gap
than the one #143 names, and it is the reason the sink surface here is currently so small.

## Consequences

- The `nosemgrep: swp-unvalidated-url-sink` directive in `icon-registry.tsx` **stays, and says
  something different**. The draft claimed it would be removed; that was wrong, and implementation is
  where it showed. `swp-unvalidated-url-sink` is an exact-shape matcher with no taint analysis — it
  says so in its own description — so it flags *any* non-literal `src` and cannot see a guard on the
  line above. The suppression now asserts "validated here" rather than #139's "unfixed, tracked as
  #141", which is what a suppression is actually for. The rule stays at **zero findings**, and a new
  unguarded sink still trips it.

  The alternative — a `pattern-not` carve-out for a `src={safeAssetSrc(...)}` shape — was considered
  and rejected: it would force the guard to be written inline at every sink to satisfy a matcher,
  letting the lint dictate the code's shape rather than the other way round.
- The four "safe `{asset}`" promises (doc 07:155, doc 07:399, ADR-0019:17,
  `actions-framework.md:32`) get a definition to point at; doc 09 §Known gaps item 2 closes.
- `sounds[]` and `actions[].icon` gain server-side validation they have never had. That is a scope
  increase over the issue as filed, and the reason the issue as filed would have left a hole.
- A metadata author who wants a cross-origin icon now gets a publish error instead of an icon that
  silently fails to render under CSP. That is a strictly better failure.
- **Operational**: because refs are relative, an app's icon and sound files must be deployed to the
  **origin serving the shell** — which under ADR-0025's `img-src 'self'` was already true, but was
  nowhere written down. doc 11 gains a line saying so, since "publish metadata referencing
  `icons/x.svg`" is otherwise an instruction with a missing step.

## Alternatives considered

**Client-side check only** (issue option 1). Cheap and local, but it makes every client the
enforcement point for a rule about *published* data, and leaves the server happily storing metadata
it knows is unusable. The server is where a publish can be refused with a message.

**Server-side check only** (issue option 2). The right gate, but a client that trusts whatever a
server sends has no defence against an older or misconfigured server — and the interpreter already
drops malformed metadata, so the fail-safe costs one predicate at a seam that exists.

**Rely on CSP alone** (issue option 3). It genuinely does bound the impact, and is why this is not
urgent. But it turns a metadata error into an invisible runtime failure (an icon that never appears,
a sound that never plays, with a console violation as the only clue), and it makes the repo's
security posture depend on every deployment's proxy being configured correctly — which ADR-0025
already flags as the one thing this repo cannot enforce.

**Allow `https:` cross-origin.** Rejected for now: it contradicts the shipped `img-src 'self'`, and
it forces the two implementations to agree on host canonicalization across Java and JS — the exact
class of problem that took #140 two extra review rounds to get right in *one* language.
