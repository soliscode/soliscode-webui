---
gitlab-project: soliscode/soliscode-webui
gitlab-project-id: 83231365
---
# soliscode-webui: the project file for the soliscode plugin

The values the soliscode plugin's shared skills and agents read for this project (soliscode-parent's `docs/design/reference/claude-plugin.md`, "The project file"). Added in T-0395, from what this project's own copies of the skills (`proceed`, `codex-review`, `codex-design-review`) and the reviewers said of it. Where `CLAUDE.md` departs from the shared rules, `CLAUDE.md` wins.

## Project

SolisCode WebUI, a metadata-driven framework for real-time financial web UIs: a Java 25 backend and a TypeScript client exchanging streaming tables, charts, forms and commands over the conflated WebSocket protocol SWP, with a pluggable data-source backend.

## Labels

- `workflow::planned`, `workflow::in-progress`, `workflow::blocked`: a task's status (`soliscode:gitlab-task`).
- This project's own: `server`, `client`, `protocol` (an SWP change), `security`, `ci`, `perf`, `bug`, `open-question` (an open design question), and the milestone label `M8`.
- `fix` and `quality` are group labels this project may use.
- The label picker shows every group label (`component:C-*`, `feature::F-*` and the rest belong to other projects). Never put one on an issue here unless it is listed above, and never delete or rename a group label: that changes it for every project in the group.

## Other projects

soliscode-parent is `soliscode/soliscode-parent` (`72688995`), soliscode-common `soliscode/soliscode-common` (`88563715`), soliscode-test `soliscode/soliscode-test` (`72689075`), soliscode-quant `soliscode/soliscode-quant` (`88456548`), soliscode-market `soliscode/soliscode-market` (`82409862`), soliscode-simulator `soliscode/soliscode-simulator` (`82914008`). A blocker there is written fully qualified (`**Blocked by:** soliscode/soliscode-parent#M`) and linked with that project's ID as `target_project_id`.

## Decisions that are the user's

An SWP change that is not additive within a minor version; a change to a published surface (`webui-datasource-spi`, `webui-datasource-tck`, `@soliscode/panel-sdk`) that breaks an out-of-repo plugin or pack; a new dependency (Maven compile scope, or a client runtime dependency) or a licence the allowlist does not admit; a new start-up refusal, a setting or its default; a security model change (doc 09); anything `CLAUDE.md` or `.claude/rules/` says needs the user's approval (a skip switch, a narrowed gate, a suppression); how to handle a gate that fires on code the task did not touch; publishing a release (`release` skill); splitting or descoping a task's acceptance list.

## Design

Read `docs/design/README.md`, the numbered specs under `docs/design/system/` that the change touches, the component, feature or module spec under `docs/design/`, and the ADRs it relates to (`docs/design/decisions/`). Read `.claude/review-discipline.md` before a design with more than one moving part, and establish the facts first (`CLAUDE.md`, "Before designing a change"): every call site, what each component can see, what a failure does, the module dependency directions, each with the command that proves it.

A task's design is written under `docs/design/`, with an ADR for a hard-to-reverse decision (a new dependency, a protocol shape, a data or security model, a cross-cutting pattern); a small task's design may be written on its issue. A task with no design change skips the design review. Where the docs and the code disagree, the code says what exists; fix the doc in the task, or say why not.

## Implement

- For a bug, reproduce it first with a failing test, and keep the test. An issue's premise or suggested fix can be wrong.
- Write the hostile-input test while implementing, and measure anything that parses untrusted input.
- For every claim the change rests on, make the mutation that should break it and confirm a test goes red (`CLAUDE.md`, "Safety claims"; a mutation must compile).
- Cross-language behaviour is pinned by a shared fixture both languages run (`metadata/vectors/`, `protocol/swp/vectors/`); extend it, don't fork the logic. A protocol change bumps the minor in both languages and registers new frames in both codecs.
- A change to a published surface runs its out-of-repo template gate (`CLAUDE.md`, "Build and quality gates").
- Keep `docs/design/` in step with the code. What a consumer sees differently (a removed export, a new refusal, an install step) goes in the issue's Outcome, not `RELEASES.md`; a parent task's Outcome also carries its child tasks' (they ship in its squash commit, whose subject names only the parent), which only a release writes (`CLAUDE.md`, "The soliscode plugin").

## Review focus

**Read first:** `CLAUDE.md` (the gates, conventions and departures), the `.claude/rules/` files for the areas the diff touches (`server.md`, `client.md`, `release.md`), `.claude/review-discipline.md` (how claims are verified here: most past findings were a claim about what the code does, or what cannot happen, asserted without proof), and the `docs/design/` specs and ADRs the change touches. This project has no `constitution.md` or `architecture.md`: the numbered system specs take their place (`04-system-architecture.md`, `05-frontend-architecture.md`, `06-backend-architecture.md`, `08-protocol.md`, `09-security.md`, `12-monorepo-layout.md`).

**What to look for:**
- **Correctness**: logic errors, races, null and undefined handling (TypeScript's `noUncheckedIndexedAccess`: an indexed access is `T | undefined`), error handling, resource leaks, edge cases.
- **The gates**: anything that would trip a gate in `CLAUDE.md` or `.claude/rules/` (Checkstyle, coverage, the enforcer, ErrorProne and NullAway, strict-type-checked ESLint, knip, the security checks); a published surface changed without its template gate run.
- **Protocol and cross-language drift**: an SWP change that is not additive within a minor or does not bump it in both languages; a frame registered on one side only, or without shared codec vectors; behaviour in both languages forked rather than pinned by a shared fixture; a breaking change labelled additive.
- **Claims**: each claim in the change, a comment or the issue ("X cannot happen", "Y already handles this") needs a test that fails if it is false; name a claim that only a mutation could prove and was not mutated. A check inside a pipeline (the release, e2e set-up) is checked in the pipeline's order.
- **Tests**: new behaviour covered with meaningful assertions, edge and failure cases; no timing or order dependence (no wall-clock budgets in client tests; ECharts' `getOption()` can be a frame ahead of the rendered chart).
- **Spec alignment**: code that drifts from its `docs/design/` spec, or a spec left stale.
- **Security**: input validation, authorization (`requiredRoles`), injection, secret and token handling; untrusted input parsed without a bound.
- **Quality**: dead code, naming, and whether the change matches the surrounding idiom (comment density, the file's conventions).
- **Design reviews**: internal and cross-document consistency, a hard-to-reverse decision without an ADR (or contradicting one without superseding it), undefined failure modes, acceptance criteria that cannot be tested, and the risks: performance against `03-nfr-and-slos.md`, backward compatibility, migration and operations. `docs/design/` has no Built / Designed markers (`CLAUDE.md`), so don't ask for them.
- **What a consumer sees**: recorded in the issue's Outcome, not under `## Unreleased` in `RELEASES.md` (`CLAUDE.md`).

**Commands a reviewer may run** (read-only): `git diff`, `git log`, `grep`, `glab issue view`, a single targeted test (`mvn -B -pl server/<module> -Dtest=Class test`, or `pnpm --filter <package> test -- <file>`) to confirm a finding, only if no other build is running (`pgrep -f maven` and `pgrep -f turbo` show none). Probe only in a fresh scratchpad directory with its own `node_modules`; never modify the repository's files. No build in a design review, never `mvn install`, and never `tools/release/gates.sh` (it records evidence).
