# SolisCode WebUI — working conventions

A metadata-driven framework for real-time financial web UIs: streaming tables, charts, forms, and
commands over a conflated WebSocket protocol (**SWP**), with a pluggable data-source backend.

- **Design docs** (authoritative): [`docs/design/`](docs/design/README.md) — `system/` (numbered, e.g.
  `08-protocol.md`, `05-frontend-architecture.md`), `components/`, `features/`, `modules/`, and
  `decisions/` (ADRs). Read the relevant spec before changing a subsystem; align to it.
- **Plan**: [`docs/design/system/14-implementation-plan.md`](docs/design/system/14-implementation-plan.md)
  (milestones M0–M8).
- **Layout**: [`docs/design/system/12-monorepo-layout.md`](docs/design/system/12-monorepo-layout.md).

## Repo layout

| Path | What | Toolchain |
|---|---|---|
| `server/` | Java 25 backend, Maven multi-module (`webui-*`) | `mvn` |
| `client/packages/*`, `client/apps/*` | TypeScript, pnpm + Turbo workspace (`@soliscode/*`) | `pnpm` |
| `protocol/swp/` | `.proto` sources + cross-language `vectors/` | `buf` |
| `docs/design/` | system docs, component specs, ADRs | — |

Generated code is **never committed** and is regenerated at build time: protobuf Java into
`server/.../target/generated-sources`, Protobuf-ES TS into `client/packages/protocol/src/gen/`
(gitignored). `buf` must be on `PATH`; plugin versions in `buf.gen.yaml` are pinned for reproducible
gencode — do not float them.

## Build & quality gates

Run these before opening or merging an MR; **all must be green.**

**Server** — `mvn verify` (use the system `mvn`, not a wrapper). The gates, enforced per module:
- **Checkstyle** — `config/checkstyle/checkstyle.xml`. Notable rules: `ImportOrder` (groups
  `java` → `javax` → `jakarta` → `net` → `org` → `com`; within `com`, `com.fasterxml` before
  `com.soliscode`), `HiddenField` (constructor params must
  not shadow fields — rename them), `DeclarationOrder` (static fields before methods), `LineLength` 120,
  and no `Thread.sleep` in tests.
- **JaCoCo coverage** — line ≥ 0.80 globally; branch ≥ 0.00 by default but **≥ 0.90** in
  `webui-protocol`, `webui-conflation`, `webui-view-engine`. The check sees only the tests that ran, so
  running a single test class can trip the gate — run the whole module suite (`mvn verify -pl <module>`).
- **surefire/failsafe `failIfNoTests`** — a module where **no test ran** fails instead of reporting
  `Tests run: 0` under BUILD SUCCESS (#215). Keyed to the *executed* count, not the scan, so it covers
  both "nothing found" (`No tests to run!`) and "found but all filtered" (`No tests were executed!`).
  It is per *module*, so on its own it does **not** catch an inherited suite silently contributing
  nothing — a sibling test class keeps it quiet. But that is the half where removing the test framework
  is a *compile* error, because those siblings import the framework themselves — so for the shapes
  present in this repo the two cover complementary halves, which is the argument #216 closed as
  declined on. Not a general partition: siblings using a *different* engine would keep the count
  nonzero and compile fine, leaving an inherited suite to vanish quietly (ADR-0037 §Alternatives).
  `-DskipTests` / `-Dmaven.test.skip` short-circuit before it. A module with no tests *yet* either
  builds with `-DskipTests` or sets its own `<failIfNoTests>false</failIfNoTests>`.
  Selector runs: `-Dtest=X` alone is governed by `surefire.failIfNoSpecifiedTests` (default true), so a
  non-matching selector has always failed. But `-Dtest=X -Dsurefire.failIfNoSpecifiedTests=false` — the
  reactor-wide idiom — now lands on *this* flag in every non-matching module, so pass
  **`-DfailIfNoTests=false`** with it. That works only because the value comes from a root property of
  the same name; a hard-coded `<configuration>` would make surefire's own printed remedy inert.
- **maven-enforcer** — dependency convergence (part of `mvn verify`). A second execution
  (`ban-native-deps`) keeps OSHI/JNA out of every scope but `test` (ADR-0024);
  and `tools/enforcer-selftest/selftest.sh` proves the ban is still live and correctly scoped (the
  server-side counterpart of `pnpm lint:selftest` — run it after touching the rule, and after at
  least one `mvn verify`, since it resolves offline). The OSI-approved-license policy
  (`tools/license-check`) is a separate profile: `mvn -P license-check verify`.
- **`tools/plugin-template/verify.sh`** — the template is in **no reactor**, has no `<parent>` by
  design and is named by no CI job, so a change to the **published** `webui-datasource-spi` or
  `webui-datasource-tck` can break the one consumer shaped like an out-of-repo project while
  `mvn verify` stays green (#238; it happened three MRs running). **Run it after changing either
  module's MAIN sources.** It installs those two from the working tree first — the template asks for
  `0.1.0-SNAPSHOT` from `~/.m2`, so a plain `mvn -f tools/plugin-template/pom.xml verify` can pass
  against a months-old install, the same trap `enforcer-selftest` was written around. **All four** of
  them, listed in the script — `-am` alone is not enough, because it builds a module's *upstream* deps
  and `webui-plugin-host` is a downstream sibling the template depends on directly; the first version
  of this script omitted it and reported a green gate while that jar's discovery was broken in the
  working tree. If you add a direct dependency to the template, add it there. It then asserts
  the build *exercised* the kit rather than skipping it, by **exact** executed-test counts and by name
  on `subscribedRowsBelongToTheScopeAskedFor`: the template is one of only three suites in the
  monorepo with a non-empty `scopeParams()`, and when that case was made to skip, `mvn verify` stayed
  green and a per-suite floor of "at least 8" did too — only the exact count and the by-name check
  caught it. If a legitimate kit change moves a number, update it there *after* checking which case
  stopped running. `verify.sh --released 0.1.N --repo <url>` builds the template against a *release*
  instead (no install, online, through the `webui-release` profile consumers copy); the release process
  runs it against staging before publishing.

**Client** — from the repo root (Turbo orchestrates the workspace):
- `pnpm typecheck` · `pnpm lint` · `pnpm test` · `pnpm build` · `pnpm format:check`
- `pnpm arch` (dependency-cruiser layering) · `pnpm knip` (unused exports/deps)
- **Security** (doc 09 §Browser-side): `pnpm lint:selftest` proves the security lint is live (it is
  not a duplicate of `pnpm lint` — it catches a rule that is *configured but not covering*).
  `pnpm sast` runs Semgrep through `tools/semgrep/sast.py`, which fails on a rule timeout or partial
  parse (Semgrep exits 0 on both, #247); `pnpm sast:test` runs the rule fixtures and the script's
  selftest. Semgrep and `python3` must be on `PATH` (`brew install semgrep`; knip's `ignoreBinaries`
  lists both, since neither is an npm dependency); its first run fetches the registry packs, so it needs
  network once.
  `pnpm csp:test` covers the CSP builder (`tools/csp`, ADR-0025) — the shell's policy is emitted by
  the Vite dev/preview servers, and `vite preview` reads its config once at startup, so a preview left
  running from before a policy change serves the old header. Since #164 the e2e configs never reuse a
  server they did not start, so that is a fast failure ("port already used") rather than a `csp.spec.ts`
  that goes green against a policy you just broke — **kill the leftover** (`lsof -ti:4173 | xargs kill`)
  and re-run.
- **`tools/pack-template/verify.sh`** — the panel-pack counterpart of the plugin template (#276): the
  template is in no workspace by design, so a change to the **published** `@soliscode/panel-sdk` (its
  contract, the `./vite` preset, the `./testing` kit) can break an out-of-repo pack while every
  workspace gate stays green. **Run it after changing the SDK's MAIN sources.** It packs the SDK's
  workspace closure, installs the template from those tarballs in a scratch directory OUTSIDE the repo
  (there vitest externalizes the kit, which the SDK's own tests, inlining it, cannot see), and asserts
  the EXACT test names, the EXACT kit cases and steps (`PackReport.ran`), a broken pack per kit failure
  class (`verify/`), and the preset's build output. `--tarballs <dir>` (release staging) and
  `--released 0.1.N --registry <url>` build against a release instead.
- ESLint uses `typescript-eslint` **strictTypeChecked** (root `eslint.config.mjs`). Common gotchas:
  `no-confusing-void-expression` (brace arrows that call a `void` function), `no-unnecessary-condition`,
  `restrict-template-expressions` (wrap numbers with `String(...)`), `no-floating-promises`, and
  `noUncheckedIndexedAccess` (index access is `T | undefined`).
- Per-package, filter: `pnpm --filter @soliscode/<pkg> {typecheck,lint,test,build}`.
- E2E (Playwright): `cd client/apps/dev-harness && pnpm e2e` — no manual build step. Its `webServer`
  builds and starts both ends: `tools/e2e-monolith.sh` packages the monolith **with `-am`** and runs it,
  and the preview server runs the root `pnpm build` first. Both are deliberate (#164): `mvn -pl
  server/webui-monolith-app package` bundles sibling modules from `~/.m2`, and `vite preview` serves
  whatever is in `dist/` — either one silently tests code you did not write. For the same reason no
  suite reuses a server it did not start: **kill anything on 8080/4173/4174 first**, or the run fails
  fast rather than testing it. `SC_E2E_SKIP_BUILD=1` skips the server build for a fast inner loop
  (`pnpm --filter demo e2e` / `e2e:system` are the other two suites).

## Conventions

- **Protocol changes** are additive within a minor version and bump the minor in both languages:
  `SwpProtocol.VERSION_MINOR` (Java) and, in `client/packages/protocol/src/index.ts`,
  `PROTOCOL_VERSION_MINOR` **and** the hard-coded `PROTOCOL_VERSION` string. New frames register in
  `SwpCodec` (Java) and `codec.ts` (TS). Add **shared codec vectors** under
  `protocol/swp/vectors/codec/` — they are run by both the Java `CodecVectorTest` and the TS vectors test
  to prove byte/JSON equality cross-language.
- **Cross-language drift fixtures**: behaviour that exists in both languages (e.g. form param validation,
  the `metadata/vectors/` action + action-expression fixtures) is pinned by a shared JSON fixture
  exercised by both sides — extend the fixture, don't fork the logic. A fixture may pin a **narrower**
  contract on one side: `metadata/vectors/expr/` pins accept/reject parity for both the TS parser and the
  Java `webui-expr` port, but its `value`/`bool` expectations are client-only (the server parse-checks and
  never evaluates).
- **Kafka tests** use Testcontainers `apache/kafka:4.2.1`. The `testcontainers-bom` import in the root
  POM sits **before** `spring-boot-dependencies` on purpose (#144): first-declaration-wins for
  `dependencyManagement` imports, and Boot manages `org.testcontainers:testcontainers` at a 2.x it
  does not have our per-technology modules for. Do not reorder them — a `requireSameVersions`
  enforcer rule fails the build if the group ever splits again.
- **Stale local repo**: after changing a module that a downstream module/test depends on, reinstall it
  first: `mvn -o install -pl <module> -DskipTests` (add `-Djacoco.skip=true` if no tests run). That is
  for *in-repo* work at `0.1.0-SNAPSHOT`. Other projects depend on a **release** instead.
- **Versions and releases** (ADR-0043): every pom's version is `${revision}` (default `0.1.0-SNAPSHOT`,
  declared in the root **and** in parentless `webui-bom`, pinned equal by
  `release_lib.py revision-check`). Sibling dependencies are `${project.version}`: **never a literal
  version**, or a release ships depending on a SNAPSHOT. `flatten-maven-plugin` resolves `${revision}`
  in installed poms (`.flattened-pom.xml`, gitignored). Releases (`0.1.N`, all Maven + npm in lockstep)
  are made by `tools/release/` (`gates.sh`, then `release.sh`); see its README, and `RELEASES.md`.

## Before designing a change: reconnaissance

**Written after #186 cost 13 design-gate rounds and 7 MR rounds.** Nearly every design finding was one
species: a claim about what the code *does*, asserted without checking, which the reviewer then had to
go verify. "This closes the issue" (it did not — the defect was on a path the slice never touched);
"there are three comparison sites" (there were five, and the fifth was live code the change would have
broken); "`coerce` is the single construction point" (the `principal` injection bypassed it); "publish
can check this" (publish is in a module that cannot see the thing it must ask); "collect the error
rather than throwing" (the throw had three consumers, one of them the boot). Each is two minutes of
`grep`. Each cost a round.

The gate is adversarial review of a design; it is not a way to discover what the code is. **Establish
the facts first, then design against them.** A design written *about* the code rather than *from* it
turns the gate into a discovery process, at one round per fact.

Before writing the design, for the subsystem being changed:

- **Every call site** of what is being changed, and every *consumer* of its failure. Not "who calls
  this" but "what happens to each caller when it fails" — the same throw reaching publish, activation
  and a `@PostConstruct` has three different outcomes, and the third is a server that will not boot.
- **What each candidate component can SEE.** A rule needs its inputs present: the rule that a param
  must name a claim the session supplies cannot live where the param's `type` is not in scope.
- **What a failure there actually DOES.** Refuse? Throw? Log and continue? A component that catches
  and warns *by design* cannot host a refusal, and one that runs once at boot cannot host a
  per-republish check.
- **Module dependency directions**, before claiming any component can call any other.

Write those down with the commands that establish them. A structural claim in a design — *"there are
N sites"*, *"this component refuses"*, *"X can reach Y"* — carries its proof, so round 1 verifies
rather than discovers. A claim that cannot be cheaply proved is a signal the design is resting on a
guess.

**The placement checklist**, because six of #186's findings were one shape — *a rule given a home that
cannot ask the question it needs to ask*:

> Can this component see the rule's inputs? What does a failure here do, and to whom? Who are ALL the
> consumers, and do they differ? Is it on a boot path? Does it run once, or on every change?

**Cut by blast radius, not by feature.** #186 could have shipped as three independent MRs — the
identity fix, the constraint layer, the placement rule. As one design, every newly discovered fact
reopened the whole thing.

**Write the hostile-input test at implementation time, not at review time.** #186's `OutOfMemoryError`
and a 24-second parse were found by RUNNING, after the design was approved — implementation-induced
risk a design review cannot see. When a change touches what parses untrusted input, measure it.

**Round 1 returning Criticals means the design was not ready for review**, not that the review worked.
Treat the round count as a signal about preparation.

### Safety claims: a citation is not a proof

**Written after #233 spent nine review rounds on seven Blockers that were all one mistake.** The
reconnaissance above is about what the code DOES — call sites, consumers, placement. These are claims
about what CANNOT HAPPEN, and they fail differently: *"detached sessions are covered at RESUME"*, *"a
re-point reaches no row the subscriber was not already receiving"*, *"the generation guard catches that
race"*, *"`unserve` fences them, so no subscriber is left"*. Every one was universally quantified and
discharged with a citation — and a citation proves an instance, never a universal. Each failed at the
quantifier's boundary, on the case the cited code did not reach.

> **A safety claim needs an ENUMERATION or an IMPOSSIBILITY, never an example.** Either list the paths
> by which the bad thing could happen and close each, or make the bad state unreachable.

The checks, in hit-rate order. The first three are minutes each and would have caught five of the seven:

- **Quote the whole statement into the design, not the call.** `dropForbiddenSubscriptions()` was cited
  as proof that RESUME re-authorizes; the line reads `dropped = changed ? dropForbiddenSubscriptions()
  : List.of()`. Pasting it would have ended that round before it started. Same for a null-guarded
  comparison written as a conjunction (`was != null && now != null && ...`, which answers *false* for
  the one-null case that mattered).
- **"X already handles this" — follow X to where its effect LANDS**, not to the call that schedules it.
  Thread, queue, lock. Twice the answer was "it is enqueued on `broadcastPool`", which is not the same
  claim as "it has happened".
- **Name the variable each guard guards, then list the decision's OTHER inputs.** `settledAt` guards the
  contract generation. The decision also depended on the RBAC policy, which had no generation and so no
  guard — invisible until written down as two inputs rather than one race.
- **For a comparison used as a gate, write down what it does NOT constrain.** "Same physical sources"
  does not constrain an intermediate's predicate; "same input ids" does not constrain what those ids
  compile to; `Table.equals` deliberately constrains neither. Every one of those gaps shipped as a
  Blocker first.
- **Treat an ordering-dependent claim as FALSE until the ordering is enforced.** If the argument is
  about which of two asynchronous things gets there first, it is not a containment. #233's fix only
  worked once it made the unsafe state unreachable (a re-pointed table does not keep the output its
  subscribers are attached to) instead of racing it with a faster sweep.
- **An ABSENCE needs an instrument that can see the whole window.** `await(type)` consumes and discards,
  so an absence asserted through it covers only "and nothing afterwards". Assert over a recorded frame
  list, and expect the stronger claim to fail — in #233 it did, because it was false rather than merely
  unproven.

**Express every claim as a mutation**: *if I break this, that test fails.* A claim with no such sentence
is unverified, and the honest move is to say so at the site (`UNCOVERED, not passing`) rather than let
green stand in for it. #233's mutation ledger retired two guards built on false premises and one dead
reporting path that had cost a design round of its own.

**Check what the OBSERVER can see, not just that the state exists.** Two rounds were spent designing for
a window that no caller could be inside, because every writer and every reader of it hold the same lock.
Establishing that a window exists is half the work; the other half is whether the code being written can
ever observe it.

## Slices and steps: what may be cut

**Written after #184's slice 6 spent three design-gate rounds on its own CUT rather than its content.**
Round 1 rejected it partly on stale facts; round 2 found part A unshippable without part B; round 3
found it unshippable without part C as well. The content barely moved across those rounds, and the
conclusion was that the original undivided slice had been right.

The cause was not size. It was cutting along a **conceptual** boundary — wire / limits / TTL — and
calling it blast radius. The real dependencies ran the other way: the wire made the demand value
unbounded and only the limits bounded it; the migration left stale cross-topic entries and only the
TTL cleared them. Three mutually dependent parts. No choice of slice *size* fixes that; checking the
dependency direction before cutting does, and costs minutes.

**A cut is a claim about dependencies, and it needs the same verification as any other claim** (see
the reconnaissance section above — this is the same failure in a different place).

### The test

> A slice must be **shippable alone, leaving nothing worse.**

If that cannot be stated in one sentence with evidence, it is not a slice. Applied to the example: the
wire slice alone would have made demand values unbounded, whose first symptom is a silently dropped
publish — it fails the test on inspection, before any reviewer sees it.

**The burden of proof is on the cut, not on the whole.** Default to one slice; a division has to earn
itself. This is the opposite of how #184 was run, where dividing was the default and the divisions
were then argued about at a round each.

### Slice vs step

Two different units, and most of what gets called a slice is the second:

| | means | costs when wrong |
|---|---|---|
| **slice** | independently shippable; its own issue, gate, MR | a false independence claim, found a round at a time |
| **step** | a commit inside one MR | nothing — just a smaller diff to read |

The benefit wanted from fine-grained work is *reviewable increments*, and that comes from **steps**.
The cost of fine-grained *slices* is false independence. #186 shipped as four commits in one MR and
read well; #184's slice 6 shipped as nothing for three rounds. So: **fewer, larger slices; more,
smaller steps within them.**

### Do not over-correct

#184's genuinely independent slices (1, 2, 4a–4d, 5a, 5b) shipped with no cut-related churn, because
each added a capability nothing else depended on — that is what independence looks like and it is
worth having. The rule is not "bigger". It is **do not claim an independence you have not checked.**

## MR review workflow

GitLab: `gitlab.com/soliscode/soliscode-webui`. **GitLab issues are the single source of truth for the
plan** — issue `#N` is task `N`; resume by reading open issues. Do not mirror the plan locally.

Per task, the loop is:

1. **Branch** off `main`: `feat/<milestone>-<short-slug>` (e.g. `feat/m5.20-toast-policy`).
2. **Implement**; route any *significant design change* through a Codex review **before** coding it —
   after the reconnaissance above, not instead of it. When Codex is unavailable, use the
   `design-reviewer` subagent (`.claude/agents/`) as the stand-in gate.
3. **Codex MCP review** of the MR: every MR is reviewed by the Codex MCP; findings (or an explicit
   all-clear) are posted as an MR comment, and resolutions are posted back after addressing them.
   **Fallback reviewers** — when Codex is unavailable, run the project subagents in
   `.claude/agents/`: `design-reviewer` (the pre-implementation design gate) and `code-reviewer`
   (the MR review). They return actionable findings with `file:line` refs + a verdict but do **not**
   post to GitLab — post their output to the MR yourself via `glab mr note`. A retroactive Codex
   review is still owed for any MR merged without one.
4. **Green build**: the relevant server + client gates above pass locally.
5. **Merge** (see below), then comment the MR on the issue and **close it** when the task's acceptance
   criteria are met.

- **Commits**: subject `<Milestone> (<n>/<n>): <summary>` (e.g. `M5.20 (4/n): toast rate-limit …`);
  end the message with the `Co-Authored-By:` trailer.
- **Merging — local green, not CI**: CI minutes are currently exhausted, so MRs merge on a **local** green
  build. Use `glab mr merge <N> --yes`; on a transient `405 Method Not Allowed`, retry, then fall back to
  `glab api --method PUT "projects/soliscode%2Fsoliscode-webui/merge_requests/<N>/merge"`. After merging,
  `git checkout main && git pull --ff-only`.

## Operational notes

- **pnpm supply-chain policy**: a global `minimumReleaseAge` blocks installing package versions newer than
  N days and needs the registry network. When it times out on already-cached packages, install with
  `pnpm install --config.minimumReleaseAge=0` (cached packages link without the age check).
- Background builds write logs under the temp dir; filter output (e.g. `grep -E "Tests run|BUILD|error"`)
  and clean up `*.output` files to avoid filling `/tmp`.
