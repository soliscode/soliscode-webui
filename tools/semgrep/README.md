# Semgrep — client dataflow SAST (#139 slice 2)

The dataflow half of the client security gate. The lint half (ESLint security plugins) is slice 1;
see [doc 09 §Browser-side](../../docs/design/system/09-security.md).

```sh
pnpm sast        # the gate: project rules + registry packs over client/ (via sast.py)
pnpm sast:test   # the rules' own unit tests + sast.py's selftest — run this when you touch either
```

## A scan with gaps is not a pass (#247)

Semgrep exits 0 with `Findings: 0` when a rule **did not finish** on a file. That happens in two
ways: a per-rule timeout (default 5s, which the slowest pair here, `express-ssrf` on
`app-shell.tsx`, took 4.67s of on an idle machine — so any load tipped it over), or a file only
**partially parsed**. A third way leaves no error at all: files over `--max-target-bytes` (default
1 MB) are skipped silently, so the gate passes `--max-target-bytes 0` rather than trying to detect it. `--timeout-threshold 0` does not help on its own: it only stops semgrep
*abandoning* a file after three timeouts, and a single timeout still exits 0.

So the gate is [`sast.py`](sast.py), which `pnpm sast` runs. It passes a 60s
per-rule budget (headroom, not the guard) and then reads semgrep's JSON `errors`: **any** error
fails the run, except a partial parse listed in `KNOWN_PARTIAL_PARSES` with its reason. Those are
real coverage holes — code no rule sees — printed on every run rather than silenced, and an entry
that stops occurring also fails, so the list cannot outlive the hole. Today there are two, both
semgrep TypeScript-parser limits on valid code. `sast.py --selftest` pins the check in both
directions, the same way the rule fixture pins the rules.

## What runs

| Source | Rules | Why |
|---|---|---|
| `rules/` (in this repo) | 6 | invariants specific to **this** app that no off-the-shelf pack can know |
| `p/typescript`, `p/react`, `p/xss`, `p/secrets` (registry) | ~110 | the general JS/TS security corpus, maintained upstream |

The registry packs measured **0 findings** across 338 client files when introduced, so they cost
nothing to keep green and are pure regression insurance. The project rules carry the load for what
is actually unusual here: how cross-window traffic is allowed to move, where URLs may come from, and
what may be persisted.

## Why hand-written rules at all

`eslint-plugin-*` keys on the *property being written*. That is structurally blind to a sink named
as a string — `el.setAttribute('srcdoc', dirty)` walks straight past every rule in slice 1 — and it
cannot express a rule about which module a construct is allowed to appear in. Both of those are
things doc 09 asserts in prose, and prose does not fail a build.

Each rule names the doc 09 clause it enforces in its `message`, so a developer who trips one is
pointed at the design decision rather than at a rule id.

## The fixture is not optional

`rules/swp-browser-security.{ts,tsx}` pins every rule in both directions: `ruleid:` lines MUST
match, `ok:` lines MUST NOT. Every rule finds **nothing** on the tree once the four documented
suppressions are in place — which is the point, since they encode invariants that hold — and a rule
that matches nothing is indistinguishable from a rule that is silently broken. The fixture is the only thing that tells
those two apart. `pnpm sast:test` runs it.

Two structural gotchas encoded there, both of which cost a debugging round:

- **Split by extension.** semgrep parses `.ts` without JSX. A JSX parse error in the `.ts` fixture
  fails the whole rule file's test run, not just the cases that could not parse.
- **`//` comments only.** semgrep's test harness does not read `{/* ruleid: ... */}` in JSX child
  position. Annotations there are invisible, so expected matches silently become *unexpected* ones
  and a perfectly good rule reports as failing. Bind JSX elements to a `const` so the annotation can
  sit at statement level.

## What these rules do NOT catch

Deliberate, and pinned in the fixture with `todoruleid:` (semgrep's "should match, does not yet"),
so the gaps are machine-readable rather than folklore.

**What `todoruleid:` does not do:** alert you when the gap closes. The harness subtracts those lines
from *both* the expected and the reported set, so a `todoruleid:` line passes whether or not the rule
matches it — verified against semgrep 1.173.0. They are documentation with a check available on
demand: promote one to `ruleid:` and the run tells you the truth (that is how the vacuous
`CREDENTIAL_KEY` pin was caught). The same applies to `todook:` in the other direction.

| Escape | Why |
|---|---|
| `const w = window; w.addEventListener('message', …)` | semgrep OSS does not track object identity through a local alias |
| `window['addEventListener']('message', …)` | computed member access |
| `const STORAGE_KEY = 'authToken'; localStorage.setItem(STORAGE_KEY, …)` | `metavariable-regex` matches the literal *text* bound to the metavariable, not a propagated constant. Note the const's own **name** decides it: `CREDENTIAL_KEY` would be caught, because the identifier itself matches the pattern. The fixture deliberately uses an innocuous name — pinning the other kind proves nothing |
| `el.setAttribute(ATTR, …)` with a const `ATTR` | same, with the same naming caveat |
| `win.location = url` on a **local** window handle | the bare `.location =` form enumerates receivers, because the generic `$X.location = $URL` over-matched any object with a `location` property. The `.location.href` chain on the same handle *is* caught — it is only ever a `Location`, and it is the form app-shell actually uses |

That is an acceptable ceiling because of what these rules are **for**: they are tripwires against
writing a dangerous construct *by accident*. The multi-window and credential-storage invariants hold
with no exceptions today; the URL-sink ones have one live exception (#141, suppressed and tracked).
Nobody aliases `window` to a local by accident. A determined author can evade any
syntactic matcher, and no linter in any language claims otherwise — the defence against that is
review and, for the URL/HTML sinks specifically, a CSP (#140).

The rules enumerate the *dangerous* receivers (`window`, `self`, `globalThis`, `top`, `parent`,
`opener`, and the bare global call) rather than allowlisting safe ones, because a port or channel
handler is legitimate and common: an allowlist would have to name every safe local variable in the
codebase and would fail open on the first one it did not know.

Two traps worth naming, because both are easy to reinvent.

**Exclude the shape, not the surroundings.** The bare `onmessage = $H` branch has to skip one thing:
`onmessage: HostPort['onmessage'] = null`, a field on a MessagePort shim, which is the sanctioned
path. Getting that exclusion right took three attempts, and the two wrong ones are instructive:

- `pattern-not: 'onmessage: $T = $H'` — never fires. `$T` will not bind an indexed-access type like
  `HostPort['onmessage']`.
- `pattern-not-inside: class $C { ... }` — suppresses far too much. At the rule's top-level
  `patterns:` it blinds *every* branch inside any class body, including a dangerous
  `window.addEventListener('message', …)` in a method. Even nested inside its own branch it still
  drops a bare `onmessage = handler` in a class *method*, which is an assignment to the worker global
  — and the SharedWorker core is class-based, so that is precisely where it would be written.
- `pattern-not-regex: 'onmessage\s*:'` — correct. It excludes the *declaration shape* wherever it
  appears and nothing else. Note it must be **unanchored**: semgrep's `pattern-not-regex` is not
  anchored at the match start, so `^onmessage\s*:` silently never fires.

The general lesson: an exclusion written in terms of *where the code is* will over-suppress; write it
in terms of *what the code is*. The fixture pins all of it — the shim field as `ok:`, three dangerous
receiver forms in class methods and the bare form in a class method as `ruleid:` — so reverting to
either wrong version fails the run.

**Do not filter literals with a source-text regex.** An earlier revision excluded "URLs whose source text starts with a quote". It was wrong in
both directions — `` `/x/${dirty}` `` and `'a' + dirty` escaped because they begin with a quote,
while a parenthesised literal and any const-extracted safe URL were flagged. Excluding the literal
by AST shape (`pattern-not: … = "..."`) is right on all five, because semgrep resolves propagated
constants for pattern matching. All five are pinned in the fixture.

Accepted false positives are pinned the same way, with `todook:` ("should be ok, currently flags")
— see below. Both directions of imprecision are in the fixture rather than in anyone's memory.

## Deliberate bias in the storage rule

`swp-credentials-in-web-storage` matches key names by substring, and errs toward over-matching: a
false positive costs one annotated suppression, a false negative is a bearer token sitting in
`localStorage` past logout. So a key like `tokenizeCache` or `passwordless` will flag. That is the
intended side to be wrong on.

The line that is *not* acceptable is a fragment short enough to collide with ordinary words. A bare
`auth` alternative flagged `localStorage.author` and `localStorage.authPreference`; it was dropped in
favour of naming `authorization` explicitly, and `authToken` is still caught via `token`. Both former
false positives are pinned as `ok:` cases.

## Suppressions

Four, each annotated at the call site with its argument:

- `client/packages/components/src/icon-registry.tsx` — a **real finding** (#141), suppressed because
  its fix is a design choice that issue has to make first, with the condition for removing it.
- three navigation sinks in `client/packages/app-shell/src/app-shell.tsx` — same-origin by
  construction: each `url` is `new URL(window.location.href)` with only `.hash` replaced, so no
  foreign scheme or origin can enter.

A `nosemgrep` directive must sit on the match's **start** line or the line immediately above it. For
a multi-line JSX return that is the `return (`, not the `<img` — putting it on the element does
nothing, silently.

## Versions and licensing

- Semgrep OSS engine: **LGPL-2.1**. Nothing pins its version: the gate runs the `semgrep` on
  `PATH` (ADR-0056 D5, amended). After an upgrade, run `pnpm sast:test`: it fails on one of our rules that the new version breaks.
  Nothing tests the registry packs, so a version that silences one looks like a clean scan.
- Rules in `rules/` are ours, under the repo's licence — no third-party rule text is vendored, so
  there is no third-party licence here to check.
- The registry packs are fetched at scan time and cached under `~/.semgrep`. **First run needs
  network**, like `pnpm audit`. The registry also serves Semgrep Pro rules, which the OSS engine
  skips — the counts above are the OSS-available subset.

**What "pinned" does and does not mean here.** The engine is pinned and the project rules are
in-repo, so both change only through an MR. The `p/*` packs are **not** pinned — semgrep offers no
version handle for a registry alias — so their corpus can change under us, and `pnpm sast` can
start or stop failing with no commit behind it. That is the accepted price for not vendoring ~110
rules and maintaining them by hand, and it is the reason the invariants this project actually
depends on live in `rules/` rather than being delegated to a pack. If a pack ever starts producing
noise, the fix is to drop that pack from `pnpm sast`, not to weaken a project rule.
