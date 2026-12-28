# Running tests

**There is no CI.** Nothing checks a push or a pull request by itself ([ADR-0056](../../design/decisions/adr-0056-github-and-parent-1-1-0.md), D5 as amended). Every check runs on a developer's machine, and this page is how a contributor, or a maintainer who merges, checks a change.

Run every command from the repository's root.

## Test suites

| Suite | Command | Location | Needs |
|---|---|---|---|
| Server, unit | `mvn -B -P soliscode-iterate verify` | `server/*/src/test/java`, classes named `*Test` | Docker, in the modules that test against Kafka or PostgreSQL |
| Server, integration | `mvn -B verify`, which runs the unit tests and every gate too | `server/*/src/test/java`, classes named `*IT` | Docker |
| Client, unit | `pnpm test` | `client/**/*.test.ts` and `*.test.tsx`, beside the code | Node 24 or later, 26 included, with pnpm ([setup](dev-environment.md#local-setup)), and `pnpm build` first |
| Shared vectors | Part of both unit suites ([below](#the-shared-vectors)) | `protocol/swp/vectors/`, `metadata/vectors/` | |
| End to end, dev-harness | `pnpm --filter dev-harness e2e` | `client/apps/dev-harness/e2e/` | Chromium, free ports ([below](#the-end-to-end-suites)) |
| End to end, demo | `pnpm --filter demo e2e`, `e2e:system`, `e2e:market` | `client/apps/demo/e2e/`, `e2e-system/`, `e2e-market/` | The same |
| Client benchmarks | `pnpm bench` | `client/packages/connection`, `client/packages/components` | A quiet machine. No gate runs them |

What each kind of test is for is in the [testing strategy](../../design/system/13-testing-strategy.md). The parent runs the `*IT` classes, and [its guide](https://github.com/soliscode/soliscode-parent/blob/v1.1.0/docs/guide/04-everyday-work.md#integration-tests) says how.

## Running a subset

**One Java test class or method.** Stop at `test`: at `verify`, the coverage check would measure only the tests you ran.

```sh
mvn -B -pl server/webui-expr -am -Dtest=ExprVectorTest \
    -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false test
```

Use `-Dtest='ExprVectorTest#<method>'` for one method. The last two properties let the modules that `-am` adds run no test. Both are needed: a module here fails when it runs no test, so that a suite that silently stopped running is noticed.

**One client package, or one file:**

```sh
pnpm --filter @soliscode/expr test
pnpm --filter @soliscode/expr exec vitest run src/vectors.test.ts
```

No test command builds the packages first, `pnpm test` included. A package's tests use the other packages as they were last built, so run `pnpm build` in a fresh clone and after each change to a package that others import. Without it, the tests can pass or fail against old code. After such a change, turn Turbo's cache off for the tests too, since it does not see that the other package changed, and can replay an earlier pass:

```sh
pnpm build
TURBO_FORCE=true pnpm test
```

**One browser test file:**

```sh
pnpm --filter dev-harness e2e filter.spec.ts
```

## The shared vectors

Behaviour that both languages implement is pinned by JSON files that both test suites read:

- `protocol/swp/vectors/`: how each protocol frame is encoded, and what an action's parameters may be;
- `metadata/vectors/`: expressions, formats, panels, themes and the rest of what an application definition can say.

A difference between the two ends then fails a test. When you change such a behaviour, add a case to the shared file, and run both suites. Don't write a separate test for each language. A case can apply to one side alone, and then says so: one marked `clientOnly` in `metadata/vectors/expr/expressions.json` is evaluated on the client only, though the server must still parse it.

## The end-to-end suites

The browser tests drive Chromium against the real server and a built client:

```sh
lsof -ti:8080,4173,4174          # what holds the ports, if anything
cd client/apps/dev-harness && pnpm e2e
```

- **Free the ports first.** The server uses 8080, the dev-harness 4173 and the demo 4174. No suite uses a server it did not start: one left running, such as `pnpm demo`, makes the suite fail at once. Stop it with `kill <process id>`.
- **Nothing to build first.** The suite builds the server and the client before it starts them.
- **Don't run Maven at the same time.** Both would write to the same `target/`.
- **For a quick loop,** `SC_E2E_SKIP_BUILD=1` skips building the server and the panel packs. Use it only when neither has changed since its last build.

## Before a merge: the gates

A **gate** is a check that must pass. They are all in [`tools/release/gates.list`](../../../tools/release/gates.list), a name and a command on each line. Before a merge, run those your change needs. Before a release, all of them run.

The complete table, from the files you changed to the gates, is in the [`gates` skill](../../../.claude/skills/gates/SKILL.md), which Claude Code runs as `/gates`. It decides. This is a summary of it, and a change can match several rows:

| You changed | Run |
|---|---|
| `server/`, `config/`, `examples/` or a `pom.xml` | `server-verify`, and `e2e-market` for `examples/market/` |
| `client/`, or the root's package, TypeScript or lint configuration | `client-build` first, then every other `client-*` gate but `client-version-test`, and `security-lint-selftest`, `security-sast` and `security-csp` |
| `protocol/`, `metadata/` or the `buf` configuration | `server-verify`, and every `client-*` gate |
| The metadata or the themes the server ships (`server/webui-monolith-app/src/main/resources/metadata/`, `server/webui-metadata/src/main/resources/theme/`) | Also `client-build`, then `client-test`: client tests read them |
| A panel pack's `pack.json` | Also `server-verify`: a server test reads it |
| Any JSON, YAML, TypeScript, JavaScript, CSS or HTML file, wherever it is | Also `client-format` |
| What a user sees or does, how the server runs, or the metadata it ships | Also `e2e-dev-harness`, and the demo's suites when the demo changed |
| The main code of `webui-datasource-spi` or `webui-datasource-tck` | Also `plugin-template`: it builds a plugin as an outside author would |
| The main code of `@soliscode/panel-sdk` | Also `pack-template`: the same, for a panel pack |
| Only Markdown | `client-format` |

The complete table also has the rows for `tools/`. If no row there fits your change, run `server-verify` and every `client-*` gate.

What the server's gates check is in the [parent's guide](https://github.com/soliscode/soliscode-parent/blob/v1.1.0/docs/guide/03-gates/README.md), and what webui adds to them is in [`.claude/rules/server.md`](../../../.claude/rules/server.md). [`.claude/rules/client.md`](../../../.claude/rules/client.md) explains the client's.

### Running them

Commit your change, then name the gates:

```sh
tools/release/gates.sh client-build client-lint client-test
```

`gates.sh` does what a check needs to be trusted:

- it refuses a working copy with uncommitted, untracked or unexpected ignored files. `tools/release/gates.sh --check-clean` says what is in the way;
- it checks that your installed packages match the lockfile;
- it runs the gates **one at a time**, since the server's and the client's builds delete each other's generated code;
- it turns Turbo's cache off, since a cached result can miss a change in another package;
- it records each pass for that exact tree, and a release reuses the record. Don't edit a file while it runs: a gate that passes on a tree that changed is not recorded.

`tools/release/gates.sh --status` lists what is recorded. With no name, it runs every gate not yet recorded, which takes long. Each gate's log is in `webui-gates/` in your temporary directory, and a failure prints its path.

Two gates, `enforcer-selftest` and `plugin-template`, use Maven offline, so run `server-verify` once before them.

**To check work you have not committed,** run the commands of `gates.list` yourself, and do the same by hand: the lockfile first, then one gate at a time, with the cache off. Nothing is recorded.

```sh
pnpm install --frozen-lockfile
TURBO_FORCE=true pnpm build
TURBO_FORCE=true pnpm lint
TURBO_FORCE=true pnpm test
```

### When a gate fails on a busy machine

A few client tests can fail because the machine is busy, not because of your change:

- `markdown.test.ts`, in `@soliscode/app-shell`, compares how long two parses take (#400);
- `antd-toast-notifier.test.tsx`, in `@soliscode/components`, can end with `window is not defined`, though every test passed (#365).

Run the gate again, once, with nothing else running. If it passes, say in the pull request that it failed first, and how. If it fails again, or another test fails, treat it as a real failure.

## Coverage

Both ends measure coverage each time their whole suite runs.

- **Server:** `mvn -B verify` fails below a module's `jacoco.minimum.coverage`, and below 90% of branches in the protocol, conflation, expression and view-engine modules. Integration tests don't count. The report is each module's `target/site/jacoco/index.html`.
- **Client:** `pnpm test` prints each package's coverage, and fails below the thresholds in a package's `vitest.config.ts`. Only `@soliscode/protocol` sets them.

What a test should cover is in [Testing standards](../contributing/testing-standards.md#coverage).

## Debugging tests

- **Server:** each module's reports are in `target/surefire-reports/`, and those of the `*IT` classes in `target/failsafe-reports/`. Add `-Dmaven.surefire.debug` to a one-class run, and Maven waits for a debugger on port 5005.
- **Client:** `pnpm --filter @soliscode/<package> exec vitest` runs again on each change you save.
- **End to end:** add `--ui` to step through a test, or `--trace on` to record it (`pnpm --filter dev-harness e2e filter.spec.ts --trace on`). `SC_E2E_SERVER_LOG=<file>` keeps the server's log, which is otherwise lost.
- **Many server tests fail at once with a Docker message:** Testcontainers can't reach Docker ([Development environment](dev-environment.md#docker-on-macos-with-colima)).

## See also

- [Testing standards](../contributing/testing-standards.md)
- [Testing strategy](../../design/system/13-testing-strategy.md), in the design documents
- [How a release is made](../../../tools/release/README.md)
- [CI and the Javadoc site](../maintainers/ci-cd.md)
