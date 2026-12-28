# Building

The two ends build separately: the server with Maven, the client with pnpm. Run every command from the repository's root, after [setting up](dev-environment.md).

**Run one build at a time.** Both ends generate the protocol code with `buf generate`, which deletes the generated code of both before it writes it again. A Maven build and a client build that run together can each delete what the other is compiling.

## Quick build

```sh
mvn -B verify                    # the server, with every gate
pnpm install --frozen-lockfile   # the client's packages, when the lockfile changed
pnpm build                       # the client
```

The server's jars are in each module's `target/`. The UI server itself is `server/webui-monolith-app/target/webui-monolith-app-0.1.0-SNAPSHOT.jar`. Each client package and app has its output in its own `dist/`. The [parent's guide](https://github.com/soliscode/soliscode-parent/blob/v1.1.0/docs/guide/04-everyday-work.md#the-whole-build) shows what Maven's output means.

## Server commands

| Command | What it does |
|---|---|
| `mvn -B -P soliscode-iterate verify` | The quick build, after each change: Checkstyle, ErrorProne and NullAway, and the unit tests. It installs nothing |
| `mvn -B verify` | The whole build: every gate, the unit tests and the integration tests. Run from clean, it is the `server-verify` gate ([Running tests](running-tests.md#before-a-merge-the-gates)) |
| `mvn -B verify -pl server/<module> -am` | The same, for one module and the modules it needs |
| `mvn -B clean` | Removes every `target/`, the generated protocol classes included |
| `mvn -B site` | The Javadoc: each module's in its own `target/site/en/apidocs/`, and the public API's together in the root's |
| `mvn -B -P consumer-artifacts install -DskipTests -DskipITs` | Installs `0.1.0-SNAPSHOT` into `~/.m2`, with the sources and Javadoc jars, for a project outside this repository to try |

`-DskipTests` does not skip the integration tests, so add `-DskipITs`. The [parent's guide](https://github.com/soliscode/soliscode-parent/blob/v1.1.0/docs/guide/04-everyday-work.md#the-commands) lists the commands every SolisCode project shares.

With `-pl` and no `-am`, Maven takes the other modules from `~/.m2`, as they were when you last installed them, not from your working tree.

## Client commands

| Command | What it does |
|---|---|
| `pnpm build` | Generates the protocol code and the icons, then builds every package, pack and app |
| `pnpm build --filter=@soliscode/<package>` | Builds one package, after the workspace packages it needs |
| `pnpm --filter @soliscode/<package> build` | Builds that package alone |
| `pnpm typecheck` | Checks the types |
| `pnpm codegen` | Only generates the code |
| `pnpm format` | Formats the files that `pnpm format:check` checks |

A package imports the others from their `dist/`, not from their source. After you change one package, build it before you run another package's tests, or those tests run against the old one.

Turbo caches the result of each task, and replays it when it sees no change. Put `TURBO_FORCE=true` in front of a command to make it run everything.

## Running the applications

| Command | What it runs | Address |
|---|---|---|
| `pnpm demo` | The demo, with simulated market data | `http://localhost:4174/` |
| `pnpm market` | The [example market app](../../../examples/market/README.md) | `http://localhost:4174/shell.html` |

Both build the server first, start it on port 8080, and stop both halves on Ctrl-C.

After you build the client again, close every open tab of the app: a reload is not enough. The connection runs in a SharedWorker, which keeps the old code as long as one tab is open.

## Generated code

Generated code is never committed. Git ignores it, and the builds write it again:

| Generated | From | By |
|---|---|---|
| The protocol's Java classes, in `server/webui-protocol/target/generated-sources/protobuf/` | `protocol/swp/**/*.proto` | `buf generate`, which `mvn` runs |
| The protocol's TypeScript (Protobuf-ES), in `client/packages/protocol/src/gen/` | the same | `buf generate`, which `pnpm build` runs |
| The icons, in `client/packages/components/src/gen/` | the `@phosphor-icons/core` package | `client/packages/components/scripts/generate-icons.mjs`, which `pnpm build` runs |

Never edit generated code: change its source, and build. The protocol generators' versions are pinned in [`buf.gen.yaml`](../../../buf.gen.yaml), so that everyone gets the same code. Keep them in step with the libraries the generated code runs on, as that file says.

`buf` runs those generators on `buf.build`, so generating needs the network, but no account. Two failures come from there, not from your change:

- `resource_exhausted: too many requests`: you reached the limit for use without an account. Wait, or run `buf registry login` for a higher one.
- `your Buf API token for buf.build is invalid`: a token you saved earlier no longer works. Run `buf registry login` again, or `buf registry logout` to go on without one.

If you changed no `.proto` file, `mvn -B verify -Dbuf.generate.skip=true` uses the classes already generated in `target/`. Don't combine it with `clean`, which removes them.

## What the build needs

The SolisCode parent, 1.1.0, which Maven downloads from Maven Central. Every module's version is `${revision}`, `0.1.0-SNAPSHOT` unless a release sets it.

The parent sets the version of every gate's plugin, and its guard fails the build if a POM here changes a gate. What webui adds is in the root `pom.xml`, and [`.claude/rules/server.md`](../../../.claude/rules/server.md) says what you may change there.

## Build pipeline

The server's build, in each module:

```mermaid
flowchart LR
    V[validate: enforcer, Checkstyle, licences] --> G[generate-sources: buf, in webui-protocol only]
    G --> C[compile: ErrorProne and NullAway]
    C --> T[test: unit tests]
    T --> A[prepare-package: architecture rules]
    A --> P[package: the jar]
    P --> I[integration-test: the IT classes]
    I --> R[verify: Javadoc, coverage]
```

The client's build:

```mermaid
flowchart LR
    G[codegen: buf lint, buf generate, icons] --> B[build: each package after those it needs]
    B --> A[build: packs and apps]
```

The client's checks are commands of their own, not steps of `pnpm build`: [Running tests](running-tests.md#before-a-merge-the-gates) lists them.

## See also

- [Running tests](running-tests.md)
- [The gates](https://github.com/soliscode/soliscode-parent/blob/v1.1.0/docs/guide/03-gates/README.md), in the parent's guide
- [Monorepo layout](../../design/system/12-monorepo-layout.md), in the design documents
- [Installation, from source](../../user-guide/getting-started/installation.md#from-source), for using a build rather than changing it
