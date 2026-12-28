# 12 — Monorepo and Module Layout

One repository (`github.com/soliscode/soliscode-webui`) containing protocol, server, client,
examples, deployment, and docs. Java builds with Maven (multi-module); TypeScript builds with
pnpm workspaces + Vite + Turborepo task caching. The two build systems meet at the protocol
codegen and at CI (GitHub Actions; A11).

## Tree

```
soliscode-webui/
├── pom.xml                          # Maven parent: versions, plugins, BOM
├── pnpm-workspace.yaml
├── turbo.json
├── buf.yaml / buf.gen.yaml          # protocol codegen (Java + TS)
├── .github/workflows/               # CI (ci.yml) and the Javadoc site (pages.yml)
├── docs/
│   └── design/                      # this documentation tree
├── protocol/
│   └── swp/                         # .proto sources (single source of truth)
├── server/                          # Maven modules (groupId com.soliscode.webui)
│   ├── webui-bom/                   # dependency BOM for consumers
│   ├── webui-common/                # record model, ids, errors, util
│   ├── webui-protocol/              # generated Java + codec + framing
│   ├── webui-transport-spi/         # bus abstraction
│   ├── webui-transport-tck/         # transport contract suite (ADR-0037)
│   ├── webui-transport-inproc/
│   ├── webui-transport-kafka/
│   ├── webui-datasource-spi/        # plugin SPI
│   ├── webui-datasource-tck/        # plugin conformance kit (ADR-0037)
│   ├── webui-datasource-simulator/  # market simulator source (compiled into monolith/adapter)
│   ├── webui-datasource-system/     # OSHI host-system source (demo-system app; ADR-0024)
│   ├── webui-view-engine/           # tables, virtual tables, views, windowing
│   ├── webui-conflation/            # scheduler, lanes, backpressure
│   ├── webui-session/               # sessions, resume, subscription mgr, notification fan-out
│   ├── webui-gateway/               # WebSocket endpoint, encoding negotiation
│   ├── webui-command/               # command router
│   ├── webui-expr/                  # action-expression parser (parse-check only; ADR-0019 B5b-2)
│   ├── webui-metadata/              # app-definition model, validation, service
│   ├── webui-repository-spi/
│   ├── webui-repository-sql/        # standard-SQL impl (H2 + PostgreSQL), Flyway
│   ├── webui-audit/                 # audit model, sink SPI, SQL sink
│   ├── webui-security/              # OIDC validation, RBAC, rate limits
│   ├── webui-observability/         # metric names, tracing, log conventions
│   ├── webui-plugin-host/           # adapter-role plugin loading/supervision
│   ├── plugins/
│   │   ├── webui-plugin-sql/
│   │   ├── webui-plugin-rest/
│   │   ├── webui-plugin-kafka/
│   │   └── webui-plugin-simulator/
│   ├── webui-server-app/            # Spring Boot assembly: UI-server role
│   ├── webui-adapter-app/           # Spring Boot assembly: adapter role
│   └── webui-monolith-app/          # both roles, in-proc transport
├── client/
│   ├── packages/                    # npm scope @soliscode
│   │   ├── protocol/                # generated TS + codec
│   │   ├── connection/              # SharedWorker host, window client, resume
│   │   ├── data/                    # panel stores, view models, command tracker
│   │   ├── components/              # grid, charts, forms, notifications, editors
│   │   ├── layout/                  # Dockview integration, window manager
│   │   ├── theme/                   # token sets, AntD bridge
│   │   ├── settings/                # registry, cascade, dialogs
│   │   ├── panel-sdk/               # the public panel contract (ADR-0045 D4); ./vite preset, ./testing kit
│   │   ├── app-schema/              # the advisory application-definition JSON Schema + CLI (ADR-0045 §S7)
│   │   └── app-shell/               # metadata interpreter, composition root
│   ├── packs/                       # in-repo panel packs, on panel-sdk ONLY, installed not compiled in (ADR-0046)
│   │   └── finance/                 # finance.candlestick; pack.json is also the server's declaration
│   └── apps/
│       └── dev-harness/             # component playground / manual test app
├── examples/
│   └── market-app/
│       ├── metadata/                # application definition JSON
│       ├── web/                     # thin app entry using app-shell
│       └── server/                  # simulator configs, demo plugin extensions
├── tools/
│   └── loadgen/                     # headless SWP client load generator (Java)
└── deploy/
    ├── compose/  ├── k8s/  ├── systemd/
    └── observability/               # dashboards, alert rules
```

## Maven structure

- Parent POM (`webui-parent`, the root `pom.xml`) inherits `com.soliscode:soliscode-parent`
  (ADR-0051), the shared SolisCode build. The parent sets Java 25 and the plugin versions, and
  runs the gates, each fixed so no child setting turns one off or narrows it: Checkstyle
  (`soliscode/checkstyle.xml`, main and test code), ErrorProne + NullAway on main code (modules
  with an empty `.errorprone`, which is every module with main code), Javadoc (doclint `all`,
  every module), JaCoCo line coverage at each module's `jacoco.minimum.coverage`, the enforcer
  (convergence, upper bounds, banned artifacts, duplicate classes, no `system` scope), the `*IT`
  integration tests, and two licence checks: OSI-approved in every scope, and no strong copyleft in
  the shipped ones (`soliscode-license-shipped`), which is webui's licence policy (ADR-0056 D4). Its
  gate guard (`soliscode-guard*`) fails `validate` if a child changes a gate.
- What `webui-parent` adds, in executions whose ids don't start with `soliscode-`:
  `webui-checkstyle` (`config/checkstyle/checkstyle.xml`), `webui-branch-coverage` (branch ≥
  `jacoco.branch.min`: 0.90 in protocol, conflation, expr and view-engine), ErrorProne on test
  code (`default-testCompile`), `webui-enforcer` (`requireSameVersions` on Testcontainers,
  `banDuplicatePomDependencyVersions`), `ban-native-deps` and `ban-test-frameworks-outside-test-scope`.
  It keeps its own `dependencyManagement` (the
  `testcontainers-bom`, `slf4j-bom` and `prometheus-metrics-bom` imports before Spring Boot 4's BOM, #144 and ADR-0056 D3),
  `failIfNoTests` for Surefire and for the modules with integration tests, and shade. `webui-bom` and `tools/plugin-template` have no parent.
- Module dependency rule (enforced by ArchUnit + Maven): `*-spi` modules depend only on
  `webui-common`; assemblies (`*-app`) are the only modules that depend on Spring Boot
  starters — library modules use plain Spring/`jakarta` APIs so they stay framework-light.
- Protocol generation: `buf generate` produces Java into `webui-protocol/target/generated` and
  TS into `client/packages/protocol/src/gen` — run via Maven plugin and pnpm script
  respectively, both invoked from CI before compile; generated code is not committed.
- Plugins build as shaded plugin jars with a manifest declaring SPI version; the plugin TCK
  (**`webui-datasource-tck`**, its own artifact since ADR-0037) is a reusable test kit every plugin
  module runs, added at test scope. It carries JUnit at compile scope so the kit brings its own engine,
  which only it and `webui-transport-tck` (the transports' kit) may do, and is the reason the `*-spi` rule below can stay absolute.

## Client build

- pnpm workspaces; each package builds with Vite lib mode (ESM), apps with Vite. TypeScript
  strict; ESLint + Prettier; Vitest per package; Playwright in `client/apps/dev-harness` and the
  example app.
- Versioning: all `@soliscode/*` packages version in lockstep with the repo release (single
  version, semantic; ADR-0015). Changesets not needed while versions are locked. The client's
  HELLO `ver` is that release version, set at build time by `tools/client-version` (ADR-0043
  §Consequences).
- The optional unified build (`-Pwith-client` Maven profile) drives pnpm via
  `frontend-maven-plugin` so `mvn verify` can build everything for release; day-to-day dev uses
  the native toolchains directly.

## CI pipeline (GitHub Actions)

`.github/workflows/ci.yml` (ADR-0056 D5) runs the fast checks on a push to `main`, on a pull request, on a
push of a task branch (`T-*`), and by hand:

| Job | Runs |
|---|---|
| `codegen` | `buf lint`, `buf generate`; hands the generated Java to `server`, and the TypeScript to `client` as Turbo's cache |
| `server` | `mvn verify -Dbuf.generate.skip=true`: every server gate (ADR-0051), the licence gate and the Testcontainers tests (Kafka, PostgreSQL) included. The hosted runner has Docker |
| `client` | build, typecheck, lint and its selftest, format, architecture, tests with coverage |
| `client-quality` | knip, `pnpm audit:client` |
| `sast` | Semgrep: the rules' own tests, the selftest, the scan |

`.github/workflows/pages.yml` publishes stored Javadoc and is meant to be started only by `scripts/publish-javadoc.sh`
(ADR-0056 D6).

Not in CI, and run locally: every other gate in `tools/release/gates.list`, which a release requires (the
e2e suites, the template gates, the CSP and client-version tests, the self-tests), and the dependency CVE
audit (`mvn -P dependency-audit verify`, with `NVD_API_KEY`), which the `release` skill runs. Not built yet: the performance run with SLO assertions (doc 13; plan task 26), and the
images and charts (plan task 30).

The server's parent is on Maven Central, so a job that starts with an empty local repository needs no step of
its own for it.

## Versioning and releases

- Single release version for the repo (server + client + protocol artifacts), semantic
  versioning. The **protocol version** and **metadata schema version** evolve independently and
  more slowly; compatibility rules in ADR-0015.
- Every release is an alpha, `0.1.N`, tagged `v0.1.N`, until the user decides on 1.0 (ADR-0056 D7).
  `tools/release/release.sh` makes it on the maintainer's machine and publishes it to local
  registries (ADR-0043, ADR-0047). Maven Central and npmjs are #284 and #285.
