# ADR-0056: webui on GitHub, on soliscode-parent 1.1.0, with every gate run locally

**Status**: Accepted (the user's decisions, 2026-12-28). D5 is replaced by its amendment of the same day: there is
no CI workflow, and every gate runs locally ([#399](https://github.com/soliscode/soliscode-webui/issues/399))
**Issue**: [#398](https://github.com/soliscode/soliscode-webui/issues/398), closing
[#340](https://github.com/soliscode/soliscode-webui/issues/340),
[#338](https://github.com/soliscode/soliscode-webui/issues/338),
[#396](https://github.com/soliscode/soliscode-webui/issues/396) and
[#384](https://github.com/soliscode/soliscode-webui/issues/384) with it

**Amends** [ADR-0037](adr-0037-tck-ships-as-its-own-artifact.md) (the transport suite gets a module too),
[ADR-0043](adr-0043-pinned-releases.md) (D4's gate table, D10),
[ADR-0047](adr-0047-releases-published-locally-for-now.md) (what publishing later means) and
[ADR-0051](adr-0051-server-build-on-soliscode-parent.md) (D1's version, D2's licence list and Failsafe, D3's
managed versions, D6's reason, the CI consequence).

## Context

The code and the issues moved from GitLab to `github.com/soliscode/soliscode-webui` in December 2026, with
every issue keeping its number. The project still built on soliscode-parent 0.1.17, pinned the plugin from
GitLab, and had its only pipeline there, whose jobs failed with `ci_quota_exceeded`, so nothing checked a
push. soliscode-parent 1.1.0 is on Maven Central, and brings the NullAway JSpecify mode, a strong-copyleft
gate over what a module ships, stricter enforcer rules, and its own run of `*IT` classes.

## Decision

**D1. The parent is 1.1.0, from Maven Central.** `tools/ci/install-soliscode-parent.sh`, which built a 0.1.N
parent from its repository, is deleted: an empty local repository now resolves the parent by itself. The root
POM sets its own `<url>` and `<scm>`, since the parent's are inherited as they are.

**D2. The parent runs the integration tests.** webui's own Failsafe execution goes, or each `*IT` class would
run twice. The parent's execution sets `failIfNoTests` to false, so the seven modules that have `*IT` classes
set it back to `${failIfNoTests}` in that execution (#215: a module whose tests did not run fails). The
parent also keeps JaCoCo's agent out of these tests, so they no longer count for coverage; the floors in those
modules rest on the unit tests, and a floor that fails is met with a unit test, not lowered.

**D3. Three dependency changes the parent's enforcer asks for.**

- **SLF4J is managed ahead of Spring Boot's BOM.** Rule 5 refuses a version older than a dependency asks for;
  Boot 4.1.0 manages 2.0.18 and the parent's ArchUnit asks for 2.0.19. The `slf4j-bom` import goes when Boot
  manages 2.0.19 or later.
- **So is the Prometheus client**, by `prometheus-metrics-bom`: Boot manages 1.5.1, and the Micrometer 1.17.0
  it manages too asks for 1.7.0. Both servers' `/actuator/prometheus` now runs on 1.7.0.
- **`commons-logging` is replaced by `org.slf4j:jcl-over-slf4j`.** Rule 7 bans the former, which Spring
  Framework 7 brings through `spring-core` and calls for its own logging; the bridge has the same API on
  SLF4J, where commons-logging already sent it. The four modules with Spring dependencies
  (`webui-repository-sql`, `webui-audit`, `webui-monolith-app`, `webui-adapter-app`) exclude it on each one and
  declare the bridge. The exclusions are on the dependencies, not in the root's `dependencyManagement`,
  because a consumer of the two libraries inherits the former and not the latter. A consumer that declares
  Spring itself still gets `commons-logging` by its own path, beside the bridge, and must exclude it too (on
  parent 0.1.19 or later its build fails until it does). `MonolithJarLoggingIT` checks that the packaged
  server holds the bridge and no `commons-logging`; that a started server logs Spring's lines was checked by
  hand (#398). `webui-adapter-app` has only the enforcer.

Rules 6 and 8 to 11 found nothing.

**D4. The licence policy is the parent's gate.** `soliscode-license-shipped` refuses 20 strong-copyleft
licences at compile, runtime and system scope, in every `mvn verify`, over SPDX ids rather than licence names.
webui's `license-check` profile, `tools/license-check/` and the `server-license` gate are deleted. The rule is
the same: weak copyleft and the GPL with the Classpath exception may ship, strong copyleft may not. The list is
wider: any other OSI-approved licence now passes with no review here, and that includes five the parent calls
arguable, `CPAL-1.0`, `EUPL-1.1`, `EUPL-1.2`, `RPSL-1.0` and `Watcom-1.0`, some with terms on network use.
webui ships none of them today. Tightening the list is a change in soliscode-parent, the user's. The client's dependencies are still unchecked (#283).

**D5. GitHub Actions runs the fast checks only** (`.github/workflows/ci.yml`), on a push to `main`, a pull
request, by hand, and on a push of a task branch (`T-*`), which is how a workflow change is tried before it
merges:

| Job | Runs | Was |
|---|---|---|
| `codegen` | `buf lint` and `buf generate`; its Java output is the `server` job's input, and its Turbo cache (the TypeScript) the `client` job's | `codegen:buf` |
| `server` | `mvn verify -Dbuf.generate.skip=true`, on the Java from `codegen` | `build:server` |
| `client` | build, typecheck, lint, the lint's selftest, format, arch, test | `build:client` |
| `client-quality` | knip, `pnpm audit:client` | `quality:client` |
| `sast` | Semgrep's rule tests, the selftest and the scan | `quality:sast` |

The hosted Ubuntu runner has a Docker daemon, so the Testcontainers tests run in `server` with no service to
declare (#338). Everything else runs locally only, so a green CI run is **not** the release gate:
`tools/release/gates.list` is. It holds the e2e suites, the template gates and the self-tests. The dependency
CVE audit (`mvn -P dependency-audit verify`) is in neither, because it needs an NVD key: the `release` skill
runs it before `release.sh`, and asks the user when there is no key. The placeholder jobs (`perf:slo`, `package:images`, `publish:artifacts`) checked
nothing and are not carried over; doc 12 says what they were for.

Every action is pinned by commit SHA, and the Semgrep image by digest, with the version in a comment. In
`ci.yml` the token has `contents: read` alone, no job reads a secret, and checkouts do not persist the token,
so a pull request from a fork runs with nothing to take.

**D5, amended (2026-12-28, the user's decision, [#399](https://github.com/soliscode/soliscode-webui/issues/399)): no CI. Every gate runs locally**, as in
soliscode-parent and the sibling libraries. `ci.yml` is removed, and the text above is history. The one workflow
left is `pages.yml` (D6), which builds nothing and runs no gate.

- **Every command `ci.yml` ran still runs before a release.** `tools/release/gates.list` already held all of them
  but two: `server-verify` (the Testcontainers tests included), the `client-*` gates (`client-build` runs
  `buf lint` before it generates), `security-lint-selftest`, `security-sast` and `security-sast-test`.
  `pnpm install --frozen-lockfile` is `gates.sh`'s own first step. `pnpm audit:client` stays out of `gates.list`
  for ADR-0043 D4's reason (advisories drive it, not the tree), and the `release` skill runs it beside the CVE
  audit.
- **Before a merge, only the gates the change needs run**, chosen by the `gates` skill. CI ran its whole set, with
  no Turbo cache and a frozen lockfile, on every push, and that covered for gaps in the skill, closed with
  this change where they were found. The skill now forces Turbo to run each task (a cached lint does not see a
  type changed in another package), checks the lockfile first, and selects the gates of every build that reads a
  changed file from outside its own tree (the bundled metadata and theme, the packs' `pack.json`, the examples,
  `tools/csp`, `tools/client-version`).
- **What it gives up.**
  - Nothing checks a pull request or a push to `main` by itself: whoever merges runs the gates. A gate the
    skill's table does not select is first run at the next release.
  - Nothing builds the tree on a clean Linux machine, so a dependency on the developer's own machine shows only
    when someone else builds it.
  - The versions of Semgrep, Node and the JDK that CI fixed are now those on the developer's machine.
    `pnpm sast:test` shows one of our own rules that a Semgrep version breaks; nothing tests the registry packs.
  - An advisory on a client dependency is seen at the next release, not at the next push.
- **A task branch is not pushed.** The exception was for trying a workflow change.

**D6. The Javadoc is published to GitHub Pages**, by the parent's `scripts/publish-javadoc.sh`,
`scripts/pages-site.sh` and `.github/workflows/pages.yml`, copied unchanged. It is meant to be
started only by that script, for a version whose tag is on GitHub. So it follows ADR-0047's "publishing later"
and is no part of a local release. Only a release whose tag contains this change is published: the script
builds from the tag's own POM, and 0.1.3 and earlier are on a parent without these settings.

- **What is published is the public API**: `webui-common`, `webui-datasource-spi` and `webui-datasource-tck`,
  about 3 MB a version against 35 MB for every module (the user's decision). The root POM's
  `soliscode.javadoc.site.skippedModules` names all the others, so a new module is
  published unless it is added there; nothing checks that. The TypeScript packages are not on the site.
- **The transports' contract suite moves to its own module, `webui-transport-tck`** (ADR-0037's amendment):
  the script's build cannot resolve the test-jar it was in.
- The site is `https://soliscode.github.io/soliscode-webui/`. It is empty until a release's Javadoc is published.

**D7. Every release is an alpha, before 1.0.** The version stays `0.1.N` and `release.sh` accepts no other
(`valid_version`). The parent and the sibling libraries went to 1.x; webui does not follow until the user
decides it. That includes the first public release (doc 16, #270) and plan task 30, which said `v1.0.0`:
docs 14 and 16 now say `0.1.N`. On GitHub a release is marked as a pre-release, by
`gh release create v0.1.N --verify-tag --prerelease`, run before the Javadoc script, which would otherwise
create the release unmarked.

**D8. Remote publishing is Maven Central and npmjs, when it is built.** ADR-0043 D10 planned GitLab's package
registries. That plan is withdrawn. #284 and #285 hold the replacement, and `release.sh` still refuses any
Maven repository that is not `file://`.

## Alternatives considered

- **Every former job in Actions.** Rejected by the user: the e2e suites are load-sensitive (#224, #235), and
  the CVE audit depends on the NVD service and a key.
- **Keep webui's licence allowlist beside the parent's gate.** Two lists for one policy, matched on spelling
  in ours (#253 was such a mistake).
- **Set `failIfNoTests` once, in `pluginManagement`.** The parent's value is in its execution, which wins over
  a child's `pluginManagement`, so it would have no effect.
- **GitHub Packages in D10's place.** It asks a consumer for a token even to read a public Maven package,
  and doc 16's goal is a public release.

## Consequences

- A clone builds with nothing installed first: `mvn verify` and `pnpm install`.
- Nothing on GitHub checks a push to `main` or a pull request (D5, amended); branch protection is #40.
- Every `mvn verify` checks the licence policy.
- Pages is on (source: GitHub Actions), and so is private vulnerability reporting (the user's decision,
  2026-12-28).
- The ADRs keep the sentences that record what was decided for GitLab, with amendments pointing here. Their
  issue links now lead to GitHub, where the numbers are the same.
