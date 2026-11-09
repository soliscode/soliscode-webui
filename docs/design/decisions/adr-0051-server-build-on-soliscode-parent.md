# ADR-0051 — the server build inherits soliscode-parent

**Status**: Proposed (#330), 2026-11-09. The owner chose the slicing and the parent change
(2026-11-09: "Prep MRs, then switch"; "Yes, change + release 0.1.7").
**Issue**: #330 ("Server build: inherit soliscode-parent instead of webui's own parent POM")

**Amends** [ADR-0043](adr-0043-pinned-releases.md) D2/D7: a released webui POM names a parent, so
the release repository must also hold that parent's POM (D6 below).

## Context

`com.soliscode:soliscode-parent` is the shared build of the SolisCode Java libraries
(`~/aidev/soliscode-parent`, released locally into `~/.m2`). It sets Java 25, the plugin versions and
seven managed libraries. It also runs the gates, each fixed so that no child setting turns one off or
narrows it: Checkstyle on main and test code, ErrorProne and NullAway, Javadoc, line coverage, the
enforcer and a licence check. A **gate guard** (enforcer executions `soliscode-guard*`) fails the build
at `validate` when a child changes a gate's plugin version, its dependencies, the settings it fixes, or
anything that narrows it. soliscode-common, soliscode-quant, soliscode-test and market already build on
it; webui has its own 774-line root POM with its own copy of most of these.

A trial on `main` at 154fc195 put the root POM on 0.1.6 and built each module alone against the
installed snapshots. Results and commands are in #330's reconnaissance note:

| Gate | Findings today |
|---|---|
| Checkstyle (the parent's `soliscode/checkstyle.xml`, Checkstyle 13.4.2) | 54 (23 `ConstantName`, 19 `TestMethodName`, 10 `FinalParameters`, 2 `HideUtilityClassConstructor`) |
| ErrorProne 2.52.0, every warning fails | ≥45 |
| NullAway 0.14.3 at ERROR over `com.soliscode` | ≥270 in 15 modules (monolith-app hit javac's cap of 100); no main source uses `@Nullable` |
| Javadoc, doclint `all`, warnings fail | ~1,620 in 25 modules (839 missing `@param`, 399 missing comment, 310 missing `@return`); webui-protocol, generated code included, has 0 |
| Licences | 1: `oshi-core:6.8.0` declares `SPDX-License-Identifier: MIT`, a spelling the parent doesn't map |
| Enforcer (convergence, duplicate classes) | 0 |
| Line coverage | webui-protocol 0.007: buf's Java packages aren't named `generated`, so the parent counts them |

The guard accepts executions with ids of webui's own beside the gates. `mvn -o -pl
server/webui-common validate` passed with `webui-checkstyle` (webui's rules),
`webui-branch-coverage`, `webui-license-allowlist`, `ban-native-deps` and
`ban-test-frameworks-outside-test-scope`. market's move (its T-0371) has the same shape.

## Decision

**D1. The parent.** The root POM's parent becomes `com.soliscode:soliscode-parent:0.1.7` with an empty
`<relativePath/>`. Modules keep the root as their parent, and the root keeps `${revision}` (ADR-0043).
`webui-bom` and `tools/plugin-template` keep having no parent: the BOM is imported by consumers, and the
template is shaped like an out-of-repo plugin (#238). `.mvn/jvm.config` already has the parent's
lines. Every module with main code gets an empty `.errorprone` and its own `jacoco.minimum.coverage`.

**D2. webui's stricter rules stay, as executions of webui's own.** The parent's gates are a floor.
What webui checks beyond them, it keeps in executions whose ids don't start with `soliscode-`, so the
guard leaves them alone and they can't weaken a gate:

- `webui-checkstyle`: `config/checkstyle/checkstyle.xml` (import order, `HiddenField`,
  `DeclarationOrder`, no `Thread.sleep` in tests, …), run by the parent's Checkstyle;
- `webui-branch-coverage`: BUNDLE branch ratio ≥ `jacoco.branch.min` (0.90 in protocol, conflation,
  expr and view-engine, 0.00 elsewhere), on the parent's execution data. The line rule is the parent's;
- `webui-license-allowlist` in the `license-check` profile: `tools/license-check/allowlist.txt` over the
  shipped scopes. The parent allows every OSI licence, including GPL and AGPL. webui's policy excludes
  strong copyleft from what it ships (tools/license-check/README.md), so this list is stricter, not an
  exception;
- the enforcer's `requireSameVersions` on Testcontainers (#144), `banDuplicatePomDependencyVersions`,
  `ban-native-deps` (ADR-0024) and `ban-test-frameworks-outside-test-scope` (ADR-0037).

Surefire keeps `failIfNoTests` as a property (#215). Failsafe and shade stay webui's.

**D3. Versions.** webui keeps its own `dependencyManagement`: the `testcontainers-bom` import before
`spring-boot-dependencies` (#144), and its pins for protobuf, Jackson, CEL, Nimbus, PostgreSQL,
WireMock, OSHI, ICU4J, jqwik and ArchUnit. The parent manages seven libraries; webui uses about thirty
it doesn't. Adding each to the parent would make them every SolisCode library's versions, which isn't
this task's decision. market does the same. The parent's enforcer (`dependencyConvergence`,
`banDuplicateClasses`) passes on today's graph.

**D4. Generated protobuf Java goes under a `generated` package.** The parent leaves out of coverage
only packages with a part named `generated`, `artiogen` or `jmh_generated`, and refuses a child's
JaCoCo `excludes`. buf's `java_package` options move from `com.soliscode.webui.protocol.v1` to
`com.soliscode.webui.protocol.generated.v1`, and from `com.soliscode.webui.bus.v1` to
`com.soliscode.webui.bus.generated.v1`. The wire format is unchanged: the proto packages stay, and
only the Java package of the generated classes moves. No Java file in market, simulator or
soliscode-quant imports either package. The module-level Checkstyle `sourceDirectories` and JaCoCo
`excludes` in webui-protocol go. The parent's Checkstyle reads only `src/`, and its ErrorProne excludes
`target/generated-sources`.

**D5. Coverage exclusions go; floors are measured.** The `*Application` JaCoCo excludes in monolith-app
(0.93 with it in) and adapter-app (0.936) go. webui-transport-spi's `skip` goes. Its contract suite is
abstract and runs in inproc and kafka, so the module records no execution data, and the parent's check
then passes without measuring (it logs "Skipping JaCoCo execution due to missing execution data
file"). The switch MR states what transport-spi's minimum measures, and doesn't claim a gate there that
doesn't run.

**D6. Releases carry the parent POM.** The parent's flatten mode is `resolveCiFriendliesOnly`, like
webui's, so every installed and released webui POM names `soliscode-parent:0.1.7`. `release.sh` deploys
that POM into the release repository beside the modules (`deploy:deploy-file` from `~/.m2`). The
consumer check and `tools/plugin-template/verify.sh --released` must resolve it from there: today they
would also pass through `~/.m2`, where the parent is installed, so the check has to prove the
repository holds the parent. Only the parent POM is needed: `soliscode-build-tools` is a plugin
dependency, which a consumer never resolves. Maven Central (#284) will need the parent published there
first, or the published POMs would have to stop naming it. That is #284's decision.

**D7. The parent fix.** soliscode-parent maps `SPDX-License-Identifier: MIT` to `MIT` in
`license-merges.txt`, through its own task process, and is released as 0.1.7. It is a spelling of a
licence the parent already allows, not an exception.

**D8. Slices: prep MRs, then the switch.** Each prep MR lands on today's build and turns on, for the
code it fixes, a check equal to the parent's gate, so the code it fixes stays fixed:

1. **Checkstyle and ErrorProne at the parent's level.** Checkstyle 13.4.2, plus a second execution
   running the parent's `soliscode/checkstyle.xml` from `soliscode-build-tools:0.1.6` beside webui's.
   ErrorProne 2.52.0 with every warning failing. Fixes the 54 Checkstyle and ≥45 ErrorProne findings.
2. **NullAway, by module group.** NullAway 0.14.3 at ERROR over `com.soliscode`, with the parent's
   compiler arguments, turned on in a module by an empty `.errorprone` file (the parent's trigger).
   JSpecify `@Nullable` (parent-managed 1.0.1) on each nullable return, parameter and field. Each
   annotation is a claim about the code, so a finding is fixed by annotating only when null really
   flows there; otherwise the code changes.
3. **Javadoc, by module group.** The parent's Javadoc settings (doclint `all`, warnings fail, `show
   protected`) in an execution turned on per module, until every module has it.
4. **The switch**: D1–D6, the protobuf package move (D4), the docs (`.claude/rules/server.md`,
   `CLAUDE.md`, doc 12 §Maven structure), the enforcer self-test and the plugin-template gate.

The switch MR removes the prep executions the parent supersedes.

## Alternatives considered

- **One MR.** Rejected by the owner: about 2,000 findings and a POM rewrite in one diff can't be
  reviewed well.
- **Keep webui's own parent and copy the gates.** That's the state this replaces: two copies of the
  same rules, drifting apart (the parent is on Checkstyle 13.4.2 and ErrorProne 2.52.0; webui is on
  10.26.1 and 2.50.0).
- **Have the parent manage webui's libraries.** Rejected for this task (D3): it decides versions for
  every SolisCode library, and market, the other Spring Boot child, manages its own.
- **Configure JaCoCo to leave out the generated packages.** The guard refuses a child's `excludes`.
  Asking the parent for an exclude property would loosen the gate for every child, which is the
  owner's decision there. Moving the package is local and costs nothing at run time.
- **Drop webui's stricter licence list.** Rejected: it would let a strong-copyleft dependency ship,
  which webui's policy excludes.

## Consequences

- The server code meets the parent's gates: nullness is annotated and checked, and the public API has
  complete Javadoc, which the SPI's consumers read (the `consumer-artifacts` profile).
- A gate's version or rule changes in one place, the parent, and reaches webui when it moves to the
  next release (the parent guide's "Moving to a new release").
- Building webui needs the parent release in `~/.m2`, as for the other SolisCode libraries.
- Java code that imports the generated protobuf classes changes its imports (D4).
