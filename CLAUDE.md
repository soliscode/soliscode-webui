# SolisCode WebUI — working conventions

A metadata-driven framework for real-time financial web UIs: streaming tables, charts, forms, and
commands over a conflated WebSocket protocol (**SWP**), with a pluggable data-source backend.

- **Design docs** (authoritative): [`docs/design/`](docs/design/README.md) — `system/` (numbered specs),
  `components/`, `features/`, `modules/`, and `decisions/` (ADRs). Read the relevant spec before
  changing a subsystem, and keep code and spec aligned.
- **Plan**: GitHub issues (`soliscode:github-task`); the milestone overview is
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

Run these before "commit and merge"; all must be green.

- **Server**: `mvn verify`. The root POM inherits `soliscode-parent` (ADR-0051), whose gates run in every
  module: Checkstyle (with per-method complexity and length limits, and a copyright header on every
  Java file), ErrorProne + NullAway (`.errorprone`), Javadoc, line coverage (`jacoco.minimum.coverage`)
  and per-method missed complexity ≤ 3, ArchUnit architecture rules, the enforcer, the `*IT`
  integration tests and the licence gate (no strong copyleft in what ships, ADR-0056 D4);
  its guard fails `validate` if a POM changes one. webui adds its own Checkstyle rules, branch coverage,
  test-code ErrorProne, enforcer bans and the test-count guard.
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
- **CI** (`.github/workflows/ci.yml`, ADR-0056 D5) runs only the fast checks: `mvn verify`, the client's
  checks and Semgrep. The e2e suites and the template gates run locally, so a green CI run is not the gate.
  Pin every action by commit SHA, and give a workflow only the permissions it needs.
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
  `${project.version}`, never a literal version. Every release is an alpha:
  the version stays `0.1.N`, before 1.0, until the user decides otherwise (ADR-0056 D7). Releases are cut
  with `tools/release/`.

## Before designing a change

The design review exists to review a design, not to discover what the code does. Establish the facts
first, and write down the command that proves each structural claim ("there are N call sites", "this
component refuses", "X can reach Y"):

- every call site of what is changing, and what happens to each caller when it fails (the same throw
  reaching publish, activation and a boot path has three different outcomes);
- what each candidate component can see, since a rule needs its inputs in scope;
- what a failure there does (refuse, throw, log and continue), and whether it runs once at boot or on
  every change;
- module dependency directions, before claiming one component can call another.

**Slices**: a slice must be shippable alone, leaving nothing worse. Default to one slice; a split is a
separate task, on the user's word, once the independence is checked. Get reviewable increments from a
small diff per review round instead.
Write the hostile-input test while implementing, and measure anything that parses untrusted input.

## Safety claims

A claim about what cannot happen needs an enumeration or an impossibility, never an example. Quote the
whole statement you rely on, not just the call. Follow "X already handles this" to where X's effect
lands. Treat an ordering-dependent claim as false until the ordering is enforced. Express each claim
as a mutation ("if I break this, that test fails"), and run it; a claim with no such test is
unverified, so say so at the site.

The reasoning and the incidents behind these two sections are in
[`.claude/review-discipline.md`](.claude/review-discipline.md).

## The soliscode plugin

The task workflow, the reviewers and the shared rules come from the soliscode plugin,
`soliscode@soliscode-1.1.0`, pinned to the parent's release in `.claude/settings.json` (T-0395). Its
session hook adds the shared rules (`rules.md`: tasks, branches, reviews, context, commits, the Maven
settings file), and the path and GitHub values of
[`.claude/soliscode-project.md`](.claude/soliscode-project.md), to the context. **In a Claude Code
session, if no `soliscode:` skill is available, or the shared rules are not in the context, stop and
tell the user to install the plugin before doing anything else.** Codex and other agents outside
Claude Code read the plugin's files at the paths `AGENTS.md` names instead.

- **The plugin's**: the skills `soliscode:proceed` (a task from start to ready-to-merge),
  `soliscode:commit-and-merge` (on the user's word), `soliscode:github-task` (the task workflow in full),
  `soliscode:codex-review` (the design and code reviews) and `soliscode:docs`; the reviewers
  `soliscode:design-reviewer` and `soliscode:code-reviewer`; and the hooks (generated code under
  `target/`, the Maven settings file, the approval hook, the session hook that checks the pin).
- **For Codex**, `.agents/skills/` links to the skills in `.claude/skills/`, and `.codex/hooks.json` runs
  `.claude/hooks/protect-generated.py`: change the files in `.claude/`, never a copy.
- **This project's own**, in `.claude/`: the skills `gates` and `release`, the subsystem rules
  (`rules/`), `review-discipline.md`, the hook `hooks/protect-generated.py`, and `soliscode-project.md`
  (the GitHub repository, labels, decisions that are the user's, design, implement, review focus).
- **Moving the pin.** The parent's release is changed everywhere in one commit: the `<parent>` in
  `pom.xml`, the marketplace's name, its `ref` and the enabled plugin in `.claude/settings.json`, the
  marketplace paths and version in `AGENTS.md`, the plugin's name here, and `.claude/rules/server.md`
  (`git grep -n <old version>` outside `RELEASES.md` and `docs/design/decisions/` finds
  them all; leave `docs/.doc-templates-version`, which `soliscode:docs` writes). Then each person runs, once, from
  the root, and restarts Claude Code:
  `claude plugin marketplace add https://github.com/soliscode/soliscode-parent.git#v1.1.N` and
  `claude plugin install soliscode@soliscode-1.1.N --scope project`.

Where this file departs from the plugin:

- **The generated-code hook stays** (parent's `claude-plugin.md`, "What a child adds", steps 1 and 2,
  remove it). Webui's `.claude/hooks/protect-generated.py`, wired in `.claude/settings.json`, also
  refuses edits under `client/packages/protocol/src/gen/`, `dist/` and `node_modules/`, which the
  plugin's does not; both run on every edit.
- **A task branch may be pushed** (the shared rules, "What is pushed"), on the user's word, to try a change
  that only GitHub Actions can prove before it merges (ADR-0056 D5). Nothing else changes: the task still
  lands on `main` as one squash commit.
- **No git hooks** (`soliscode:commit-and-merge`, step 2): webui has no `scripts/install-git-hooks.sh`,
  so that paragraph does not apply. The gates below are the check, run before "commit and merge".
- **Gates on uncommitted work** (`soliscode:proceed`, step 7): `tools/release/gates.sh` refuses a dirty
  tree, and a task stops before committing, so the `gates` skill runs each selected gate's command
  directly. That records no evidence, and `soliscode:commit-and-merge` runs no `gates.sh`, so a release
  runs the whole gate set on its own tree.
- **No `## Unreleased` in `RELEASES.md`** (the plugin's review standard, "What to look for"):
  `release.sh` writes each release's notes above the first `## ` heading from the `--caller-visible`
  file the `release` skill writes (step 4), so an Unreleased section would be left below the release
  that shipped it. A task records what a consumer sees differently in its issue's Outcome instead, and
  the `release` skill (step 4) reads the Outcomes of the issues the release lists; a review checks the
  Outcome, not `RELEASES.md`.
- **No Built / Designed markers** (`soliscode:proceed`, step 6, and the design reviewer): webui's
  `docs/design/` does not mark each part. What is built is recorded by an ADR's **Status**, doc 14 and
  the closed issues; a design review does not ask for the markers.
- **Slices** (below, and `.claude/review-discipline.md`, "Slice vs step"): a slice is a separate
  task, filed only on the user's word; reviewable increments come from a small diff per review round,
  since a task lands as one squash commit.

## Operational notes

- pnpm's global `minimumReleaseAge` needs registry network; if it times out on cached packages, use
  `pnpm install --config.minimumReleaseAge=0`.
- Background builds log under the temp dir: filter output (`grep -E "Tests run|BUILD|error"`) and
  remove stray `*.output` files.
