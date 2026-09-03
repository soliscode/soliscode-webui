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
- **maven-enforcer** — dependency convergence (part of `mvn verify`). A second execution
  (`ban-native-deps`) keeps OSHI/JNA out of every scope but `test` (ADR-0024);
  and `tools/enforcer-selftest/selftest.sh` proves the ban is still live and correctly scoped (the
  server-side counterpart of `pnpm lint:selftest` — run it after touching the rule, and after at
  least one `mvn verify`, since it resolves offline). The OSI-approved-license policy
  (`tools/license-check`) is a separate profile: `mvn -P license-check verify`.

**Client** — from the repo root (Turbo orchestrates the workspace):
- `pnpm typecheck` · `pnpm lint` · `pnpm test` · `pnpm build` · `pnpm format:check`
- `pnpm arch` (dependency-cruiser layering) · `pnpm knip` (unused exports/deps)
- **Security** (doc 09 §Browser-side): `pnpm lint:selftest` proves the security lint is live (it is
  not a duplicate of `pnpm lint` — it catches a rule that is *configured but not covering*).
  `pnpm sast` runs Semgrep, `pnpm sast:test` its rule fixtures. Semgrep must be on `PATH`
  (`brew install semgrep`); its first run fetches the registry packs, so it needs network once.
  `pnpm csp:test` covers the CSP builder (`tools/csp`, ADR-0025) — the shell's policy is emitted by
  the Vite dev/preview servers, and `vite preview` reads its config once at startup, so a preview left
  running from before a policy change serves the old header. Since #164 the e2e configs never reuse a
  server they did not start, so that is a fast failure ("port already used") rather than a `csp.spec.ts`
  that goes green against a policy you just broke — **kill the leftover** (`lsof -ti:4173 | xargs kill`)
  and re-run.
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
  first: `mvn -o install -pl <module> -DskipTests` (add `-Djacoco.skip=true` if no tests run).

## MR review workflow

GitLab: `gitlab.com/soliscode/soliscode-webui`. **GitLab issues are the single source of truth for the
plan** — issue `#N` is task `N`; resume by reading open issues. Do not mirror the plan locally.

Per task, the loop is:

1. **Branch** off `main`: `feat/<milestone>-<short-slug>` (e.g. `feat/m5.20-toast-policy`).
2. **Implement**; route any *significant design change* through a Codex review **before** coding it.
   When Codex is unavailable, use the `design-reviewer` subagent (`.claude/agents/`) as the
   stand-in gate.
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
