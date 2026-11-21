# SolisCode WebUI — working conventions

A metadata-driven framework for real-time financial web UIs: streaming tables, charts, forms, and
commands over a conflated WebSocket protocol (**SWP**), with a pluggable data-source backend.

- **Design docs** (authoritative): [`docs/design/`](docs/design/README.md) — `system/` (numbered specs),
  `components/`, `features/`, `modules/`, and `decisions/` (ADRs). Read the relevant spec before
  changing a subsystem, and keep code and spec aligned.
- **Plan**: GitLab issues (below); the milestone overview is
  [`docs/design/system/14-implementation-plan.md`](docs/design/system/14-implementation-plan.md).
- **Layout**: [`docs/design/system/12-monorepo-layout.md`](docs/design/system/12-monorepo-layout.md).
- **Subsystem rules** load automatically from `.claude/rules/` when you work in that area: `server.md`
  (Checkstyle, coverage, the plugin template gate), `client.md` (ESLint, security checks, e2e, the
  pack template gate), `release.md`.

## Repo layout

| Path | What | Toolchain |
|---|---|---|
| `server/` | Java 25 backend, Maven multi-module (`webui-*`) | `mvn` |
| `client/packages/*`, `client/apps/*`, `client/packs/*` | TypeScript, pnpm + Turbo workspace (`@soliscode/*`) | `pnpm` |
| `protocol/swp/` | `.proto` sources + cross-language `vectors/` | `buf` |
| `metadata/vectors/` | shared Java/TS metadata fixtures | — |
| `tools/` | gates, templates, release tooling | — |
| `docs/design/` | system docs, component specs, ADRs | — |

Generated code is never committed; it is rebuilt at build time (protobuf Java under `target/`,
Protobuf-ES under `client/packages/protocol/src/gen/`). `buf` must be on `PATH`, and the plugin
versions in `buf.gen.yaml` stay pinned so gencode is reproducible.

## Build and quality gates

Run these before opening or merging an MR; all must be green.

- **Server**: `mvn verify`. The root POM inherits `soliscode-parent` (ADR-0051), whose gates run in every
  module: Checkstyle (with per-method complexity and length limits, and a copyright header on every
  Java file), ErrorProne + NullAway (`.errorprone`), Javadoc, line coverage (`jacoco.minimum.coverage`)
  and per-method missed complexity ≤ 3, ArchUnit architecture rules, the enforcer and a licence check;
  its guard fails `validate` if a POM changes one. webui adds its own Checkstyle rules, branch coverage,
  test-code ErrorProne, enforcer bans and the test-count guard. License policy (webui's stricter
  allowlist): `mvn -P license-check verify`.
- **Client**, from the repo root: `pnpm typecheck` · `pnpm lint` · `pnpm test` · `pnpm build` ·
  `pnpm format:check` · `pnpm arch` · `pnpm knip` · `pnpm lint:selftest` · `pnpm sast` ·
  `pnpm sast:test` · `pnpm csp:test`.
- **The full list** is [`tools/release/gates.list`](tools/release/gates.list); `tools/release/gates.sh
  <gate>…` runs gates from it one at a time on a clean, committed tree (never run two concurrently: both sides' builds run
  `buf generate` with `clean: true`). `/gates` picks the set from what changed.
- **When you change a published surface**, also run its out-of-repo template gate:
  - `webui-datasource-spi` / `webui-datasource-tck` main sources → `tools/plugin-template/verify.sh`
  - `@soliscode/panel-sdk` main sources → `tools/pack-template/verify.sh`
  - the native-deps enforcer rule → `tools/enforcer-selftest/selftest.sh`
- **E2E**: `cd client/apps/dev-harness && pnpm e2e` (it builds both ends; kill 8080/4173/4174 first).

## Conventions

- **Protocol changes** are additive within a minor version and bump the minor in both languages:
  `SwpProtocol.VERSION_MINOR` (Java) and, in `client/packages/protocol/src/index.ts`,
  `PROTOCOL_VERSION_MINOR` and the hard-coded `PROTOCOL_VERSION` string. New frames register in
  `SwpCodec` (Java) and `codec.ts` (TS), with shared codec vectors under `protocol/swp/vectors/codec/`
  that both languages run.
- **Cross-language behaviour** is pinned by one shared JSON fixture both sides run. Extend the
  fixture; don't fork the logic. A fixture may pin a narrower contract on one side (e.g.
  `metadata/vectors/expr/` value expectations are client-only, since the server only parse-checks).
- **Versions and releases** (ADR-0043): every pom is `${revision}`; sibling dependencies are
  `${project.version}`, never a literal version. Releases are cut with `tools/release/`.

## Before designing a change

The design gate exists to review a design, not to discover what the code does. Establish the facts
first, and write down the command that proves each structural claim ("there are N call sites", "this
component refuses", "X can reach Y"):

- every call site of what is changing, and what happens to each caller when it fails (the same throw
  reaching publish, activation and a boot path has three different outcomes);
- what each candidate component can see, since a rule needs its inputs in scope;
- what a failure there does (refuse, throw, log and continue), and whether it runs once at boot or on
  every change;
- module dependency directions, before claiming one component can call another.

**Slices**: a slice must be shippable alone, leaving nothing worse. Default to one slice and split
only when the independence is checked; get reviewable increments from more, smaller commits instead.
Write the hostile-input test while implementing, and measure anything that parses untrusted input.

## Safety claims

A claim about what cannot happen needs an enumeration or an impossibility, never an example. Quote the
whole statement you rely on, not just the call. Follow "X already handles this" to where X's effect
lands. Treat an ordering-dependent claim as false until the ordering is enforced. Express each claim
as a mutation ("if I break this, that test fails"), and run it; a claim with no such test is
unverified, so say so at the site.

The reasoning and the incidents behind these two sections are in
[`.claude/review-discipline.md`](.claude/review-discipline.md).

## MR workflow

GitLab (`gitlab.com/soliscode/soliscode-webui`, via `glab`) is the single source of truth for the plan:
issue `#N` is task `N`. Resume by reading open issues; don't mirror the plan locally.

1. **Branch** off `main`: `feat/<milestone>-<short-slug>` (e.g. `feat/m8.292-template-repo-id`),
   before the first edit.
2. **Design gate**, for a significant design change, after reconnaissance and before coding:
   `/codex-design-review`. The `design-reviewer` agent (the stand-in) goes first, until it is clear;
   Codex then reviews the cleared design. Codex's usage window is scarce, so it is the final gate, not
   the first pass; it is re-run only after substantive fixes, which the stand-in checks first. If Codex
   is unavailable, the stand-in's all-clear is the gate, and a retroactive Codex design review is owed,
   recorded on the open retro tracking issue (currently #308).
3. **Implement**, with commits titled `<Milestone> (<n>/<n>): <summary>` and the `Co-Authored-By:`
   trailer.
4. **Review**: `/codex-review` on every MR: the `code-reviewer` agent (the stand-in) until it
   approves with every finding resolved, then Codex, re-run only after substantive fixes, which the
   stand-in checks first. If Codex is unavailable, the stand-in's approval is the review, and a
   retroactive Codex review is owed, recorded on the open retro tracking issue (currently #308). Post
   findings and their resolutions to the MR (`glab mr note`).
5. **Merge** once the gates are green and the review is resolved:
   `glab mr merge <N> --yes --auto-merge=false --sha <reviewed HEAD>` (push review fixes first; `--sha`
   refuses to merge anything else). Without `--auto-merge=false`, glab only schedules
   the merge while a pipeline is running, and a pending auto-merge then blocks a direct merge with
   `405`; cancel it (`glab api --method POST
   "projects/soliscode%2Fsoliscode-webui/merge_requests/<N>/cancel_merge_when_pipeline_succeeds"`)
   and merge again. Confirm `glab mr view <N>` says `merged`, then `git checkout main && git pull
   --ff-only`, comment the MR on the issue, and close it.

## Context

Claude recommends clearing the context (`/clear`, or a new session) in one line of its closing report,
and never clears it itself:

- after a task merges and its issue is closed, before the next task starts (the issue, `CLAUDE.md`, the
  skills and memory carry what the next task needs);
- after a release and any message sent about it;
- before a task in an unrelated area, even mid-session;
- when the session has been compacted and a new task is about to start;
- never in the middle of a task: its review rounds, test runs and merge belong to one context.

## Operational notes

- pnpm's global `minimumReleaseAge` needs registry network; if it times out on cached packages, use
  `pnpm install --config.minimumReleaseAge=0`.
- Background builds log under the temp dir: filter output (`grep -E "Tests run|BUILD|error"`) and
  remove stray `*.output` files.
