# ADR-0051 — the server build inherits soliscode-parent

**Status**: Accepted (#330), 2026-11-09 (design gate: 2 rounds, stand-in reviewer; Codex design review owed, #308). The owner chose the slicing and the parent change
(2026-11-09: "Prep MRs, then switch"; "Yes, change + release 0.1.7").
**Implemented**: the prep MRs (D8 items 1–3, !516–!523), then the switch (D8 item 4: D1–D5), 2026-11-10:
the root POM's parent is `soliscode-parent:0.1.7`, the prep executions it supersedes are gone, and the
generated protobuf Java is under `..generated.v1`. D6, the release tooling, lands separately.
**Issue**: #330 ("Server build: inherit soliscode-parent instead of webui's own parent POM")

**Amends**
- [ADR-0043](adr-0043-pinned-releases.md) D2/D7: a released webui POM names a parent, so the release
  repository must also hold that parent's POM (D6 below).
- [protocol.md](../modules/protocol.md), "Versioning workflow", steps 1–2, **waived for one change**:
  the generated Java package move (D4). It touches `protocol/swp/**` and `buf breaking` reports it, but
  the report is about a file option, not the wire. So it bumps no `ProtocolVersion` constant (neither
  `frame.proto`'s nor `SwpProtocol.VERSION_MINOR` / `PROTOCOL_VERSION_MINOR`), and needs no `v2`
  package. The workflow stands for every other change.

## Context

`com.soliscode:soliscode-parent` is the shared build of the SolisCode Java libraries
(`~/aidev/soliscode-parent`, released locally into `~/.m2`). It sets Java 25, the plugin versions and
seven managed libraries. It also runs the gates, each fixed so that no child setting turns one off or
narrows it: Checkstyle on main and test code, ErrorProne and NullAway, Javadoc, line coverage, the
enforcer and a licence check. A **gate guard** (enforcer executions `soliscode-guard*`) fails the build
at `validate` when a child changes a gate's plugin version, its dependencies, the settings it fixes, or
anything that narrows it. soliscode-common, soliscode-quant, soliscode-test and market already build on
it; webui has its own 774-line root POM with its own copy of most of these.

A trial on `main` at b227fa03 put the root POM on 0.1.6 and built each module alone against the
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
`webui-branch-coverage` (also with the parent's generated-package `excludes` in it),
`webui-license-allowlist`, `ban-native-deps` and `ban-test-frameworks-outside-test-scope`. With a
`default-testCompile` configuration of webui's own that runs ErrorProne, `mvn -o -pl
server/webui-workspace clean test-compile` with `.errorprone` present passed. The test compile ran
with `-Xplugin:ErrorProne`, and main code got the parent's arguments. market's move (its T-0371) has
the same shape. Passing `validate` shows only that the guard accepts an execution, not that the
execution checks anything. D2 says what each one needs in order to run.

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
  `DeclarationOrder`, no `Thread.sleep` in tests, …), run by the parent's Checkstyle (13.4.2). It names
  its `sourceDirectories` (`src/main/java`) explicitly, with `includeTestSourceDirectory`. Today it
  leaves generated sources out only because it runs at `validate`, before build-helper adds them, and
  that would no longer be the only thing keeping them out.
- `webui-branch-coverage`: BUNDLE branch ratio ≥ `jacoco.branch.min` (0.90 in protocol, conflation,
  expr and view-engine, 0.00 elsewhere), on the parent's execution data. It carries the parent's three
  generated-package `excludes` (`**/generated/**`, `**/artiogen/**`, `**/jmh_generated/**`); the guard
  accepts them in an execution of webui's own. Without them, protocol's 55 hand-written branches sit
  beside 7,948 generated ones, and 0.90 can't be reached. The line rule is the parent's.
- `webui-license-allowlist` in the `license-check` profile: `tools/license-check/allowlist.txt` over the
  shipped scopes. The parent allows every OSI licence, including GPL and AGPL. webui's policy excludes
  strong copyleft from what it ships (tools/license-check/README.md), so this list is stricter, not an
  exception. It sets `<force>true</force>` and a `thirdPartyFilename` of its own. Without those it finds
  the `THIRD-PARTY.txt` the parent's `soliscode-license` wrote at `validate` up to date, logs "All files
  are up to date, skip goal execution" and checks nothing (shown in the trial; the parent's POM warns
  about the same at its `force`). A mutation proves it: a dependency outside the allowlist fails
  `mvn -P license-check verify`.
- **ErrorProne on test code**, in webui's own `default-testCompile` configuration, as today: the same
  checks at their default severities, with no `failOnWarning` and no NullAway. The parent configures
  `default-compile` only, so without this the switch would drop ErrorProne from tests, which webui
  runs today (its configuration is at plugin level, so it reaches both executions).
- the enforcer's `requireSameVersions` on Testcontainers (#144), `banDuplicatePomDependencyVersions`,
  `ban-native-deps` (ADR-0024) and `ban-test-frameworks-outside-test-scope` (ADR-0037).

Surefire keeps `failIfNoTests` as a property (#215). Failsafe and shade stay webui's.

**D3. Versions.** webui keeps its own `dependencyManagement`: the `testcontainers-bom` import before
`spring-boot-dependencies` (#144), and its pins for protobuf, Jackson, CEL, Nimbus, PostgreSQL,
WireMock, OSHI, ICU4J, jqwik and ArchUnit (*from 0.1.9, #354, ArchUnit is the parent's: its guard
refuses a child's version, and webui's pin is gone; from #372, Jackson 2 is too, at the parent's
`jackson.version`, with `jackson-bom` imported before `spring-boot-dependencies` and a
`requireSameVersions` rule on databind and core*). The parent manages seven libraries; webui uses
about thirty it doesn't. Adding each to the parent would make them every SolisCode library's versions, which isn't
this task's decision. market does the same. The parent's enforcer (`dependencyConvergence`,
`banDuplicateClasses`) passes on today's graph. Comparing `dependency:list -DincludeScope=test`
between main and the trial (monolith-app, datasource-tck, plugin-rest), three versions change:
- JUnit stays at Boot's 6.0.3, not the parent's 6.1.3. webui's `spring-boot-dependencies` import is
  declared before the parent's `junit-bom`, and the first import wins.
- JSpecify moves from 1.0.0 to 1.0.1: the parent's explicit entry beats Boot's import.
- `error_prone_annotations` moves from 2.50.0 to 2.52.0.

No test is dropped by the parent's Surefire include (`**/*Test.java`): there are no `Test*`,
`*Tests` or `*TestCase` classes. The trial ran no tests, so the switch is accepted only on a full
`mvn verify` that runs the whole suite under Surefire 3.6.1.

**D4. Generated protobuf Java goes under a `generated` package.** The parent leaves out of coverage
only packages with a part named `generated`, `artiogen` or `jmh_generated`, and refuses a child's
JaCoCo `excludes`. buf's `java_package` options move from `com.soliscode.webui.protocol.v1` to
`com.soliscode.webui.protocol.generated.v1`, and from `com.soliscode.webui.bus.v1` to
`com.soliscode.webui.bus.generated.v1`. The wire format is unchanged: the proto packages and every
message, field and number stay, and only the Java package of the generated classes moves. The
TypeScript side is unaffected: Protobuf-ES never reads `java_package`, though the descriptor it embeds carries it. No Java file in market, simulator,
soliscode-quant or soliscode-common imports either package.

This is a breaking change under buf's `FILE` rules (`buf.yaml`, `breaking: FILE`): `buf breaking`
reports `File option "java_package" changed`. It is a breaking change for Java consumers of the
published `webui-protocol` jar (BOM-managed), not for the SWP protocol. So it is a deliberate
**Java-package-only change with no SWP version bump**. protocol.md's "Versioning workflow" would ask
for a `ProtocolVersion` bump (step 1) and, on a breaking report, a major bump with a `v2` package (step
2). This ADR waives both for this change alone (see **Amends**), because the negotiated `major.minor`
describes the wire, and the wire doesn't change. No permanent `buf breaking` exception is added. The next `buf breaking`
baseline is the release that carries this change, and the change goes in that release's notes as
caller-visible (`--caller-visible`). protocol.md's file options, and server-core-modules.md's key
packages for webui-protocol, change with it. The module-level Checkstyle `sourceDirectories` and JaCoCo
`excludes` in webui-protocol go. The parent's Checkstyle reads only `src/`, and its ErrorProne excludes
`target/generated-sources`.

**D5. Coverage exclusions go; floors are measured.** The `*Application` JaCoCo excludes in monolith-app
(0.93 with it in) and adapter-app (0.936) go. webui-transport-spi's `skip` goes. The module has a test
of its own (`SingleMemberLeaseManagerTest`, 2 tests) beside the abstract contract suite, which runs in
inproc and kafka. That test gives it execution data, and it measures **0.07** line coverage. The
recon's "no data" came from the `skip` itself. The switch MR adds tests for transport-spi's main code
(its default methods and `SingleMemberLeaseManager`) until it reaches the 0.80 floor. Only if a part
can't be tested in this module does it set `jacoco.minimum.coverage` at the measured value with the
number recorded, as webui-datasource-tck's POM does. The same test is why the module passes
`failIfNoTests`.

**D6. Releases carry the parent POM.** The parent's flatten mode is `resolveCiFriendliesOnly`, like
webui's. So the released root POM (`webui-parent`) names `soliscode-parent:0.1.7`, and every module
reaches it through the root. A consumer resolving any webui module needs that POM. Only the POM is
needed: `soliscode-build-tools` is a plugin dependency, which a consumer never resolves
(`dependency:list` resolves no plugins). The parent's `junit-bom` import still comes from Central.

Today's tooling wouldn't carry it, and wouldn't notice:
- `maven_publish` copies only `com/soliscode/webui/*/<V>` from staging to `WEBUI_MAVEN_REPO`
  (`tools/release/release_lib.py`, `GROUP = "com.soliscode.webui"`);
- the installed parent is a local install (`_remote.repositories`: `soliscode-parent-0.1.6.pom>=`),
  which Maven serves for any repository id;
- `purge_m2` and `resolved-from` look only at `com.soliscode.webui`.

So the consumer check and `tools/plugin-template/verify.sh --released` would stay green with the
parent missing. The switch therefore changes the release, in release order (`.claude/rules/release.md`):
1. **Stage**: `release.sh` deploys the parent POM the root names, from `~/.m2`, into staging
   (`deploy:deploy-file`, `packaging=pom`).
2. **Publish**: `maven_publish` also copies `com/soliscode/soliscode-parent/<pv>/`. A later release on
   the same parent version accepts byte-identical files and refuses different ones (the rule it
   already applies to webui's own artifacts), and merges `maven-metadata.xml`.
3. **Prove it**: the consumer check resolves with an isolated, empty `-Dmaven.repo.local`, so the
   parent can come only from the repository (and Central). It also compares
   `com/soliscode/soliscode-parent/<pv>/*.pom` in the repository the check resolves from (staging
   before publish, `WEBUI_MAVEN_REPO` after) byte for byte with the installed file.
   `release_lib.py selftest` gets a case for the copy and the identical/different rule, and a mutation
   (parent left out of publish) must turn the consumer check red.

Maven Central (#284) will need the parent published there first, or the published POMs would have to
stop naming it. That is #284's decision.

**D7. The parent fix.** soliscode-parent maps `SPDX-License-Identifier: MIT` to `MIT` in
`license-merges.txt`, through its own task process, and is released as 0.1.7. It is a spelling of a
licence the parent already allows, not an exception.

**D8. Slices: prep MRs, then the switch.** Each prep MR lands on today's build and turns on, for the
code it fixes, a check equal to the parent's gate, so the code it fixes stays fixed:

Each check matches the parent's gate in scope as well as in settings: `failOnWarning` and NullAway
apply to `default-compile` (main code) only, as in the parent. Test code keeps today's ErrorProne,
at default severities.

1. **Checkstyle and ErrorProne at the parent's level.** Checkstyle 13.4.2, plus a second execution
   running the parent's `soliscode/checkstyle.xml` from `soliscode-build-tools:0.1.6` beside webui's.
   ErrorProne 2.52.0 with the parent's arguments (less NullAway), and `failOnWarning` on main code.
   Fixes the 54 Checkstyle and ≥45 ErrorProne findings. The ≥45 is main code only; test code moving
   from ErrorProne 2.50.0 to 2.52.0 may add error-level findings there, and this MR measures and fixes
   them. Checkstyle 13.4.2 also changes what webui's
   own rules find: 3 new `FinalParameters` hits on default methods in transport-spi. The switch
   confirms that `soliscode/checkstyle.xml` is the same in 0.1.6 and 0.1.7 (the 0.1.7 change touches
   only the licence lists).
2. **NullAway, by module group.** NullAway 0.14.3 at ERROR over `com.soliscode`, with the parent's
   compiler arguments, on main code, turned on in a module by an empty `.errorprone` file (the parent's
   trigger).
   JSpecify `@Nullable` (parent-managed 1.0.1) on each nullable return, parameter and field. Each
   annotation is a claim about the code, so a finding is fixed by annotating only when null really
   flows there; otherwise the code changes.
3. **Javadoc, by module group.** The parent's Javadoc settings (doclint `all`, warnings fail, `show
   protected`) in an execution turned on per module, until every module has it.
4. **The switch**: D1–D6, the protobuf package move (D4), the docs (`.claude/rules/server.md`,
   `CLAUDE.md`, doc 12 §Maven structure, protocol.md's file options, server-core-modules.md's key
   packages), the enforcer self-test and the plugin-template gate. It's accepted on a full `mvn verify`
   that runs every test, plus `mvn -P license-check verify`.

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
- GitLab CI's Maven jobs (`build:server`, `quality:license`, `quality:dependency-audit` and
  `integration:monolith`, which builds the server for its e2e, in `.gitlab-ci.yml`) run with a CI-local
  `maven.repo.local`, and no repository they can reach holds SolisCode's artifacts. From prep 1 on they
  can't resolve `soliscode-build-tools` (a Checkstyle plugin dependency), and from the switch on
  `soliscode-parent` too. **Addressed (#332)** without a remote repository, since SolisCode's releases
  stay local until webui's 1.0.0: each of those jobs first runs `tools/ci/install-soliscode-parent.sh`,
  which reads the parent version from the root POM, finds that release's commit in soliscode-parent's
  `RELEASES.md`, and builds the parent and build-tools (and, from 0.1.9, the architecture rules jar,
  #354) at that commit into the job's `maven.repo.local` (the same POMs and jar contents as the local
  release). CI therefore needs the release's entry on soliscode-parent's `main` on GitLab, and
  soliscode-parent's CI job token allowlist to include webui. Not yet run in GitLab CI, whose jobs fail
  with `ci_quota_exceeded`; it was run in the jobs' image (`maven:3.9-eclipse-temurin-25`), and its 0.1.9
  architecture build (#354) was run locally only.
- Java code that imports the generated protobuf classes changes its imports (D4).

## Amendment 2026-12-28: parent 1.1.0, from Maven Central (ADR-0056, #398)

- **D1:** the parent is `com.soliscode:soliscode-parent:1.1.0`, which Maven downloads from Maven Central.
- **D2:** `webui-license-allowlist` and `tools/license-check/` are deleted: since 0.1.19 the parent refuses
  strong copyleft in the shipped scopes itself. "Drop webui's stricter licence list", rejected above, was
  rejected because it would let a strong-copyleft dependency ship; it no longer does.
- **D2:** Failsafe is no longer webui's. The parent runs the `*IT` classes, and webui only turns
  `failIfNoTests` back on in the modules that have them.
- **D3:** webui also manages SLF4J and the Prometheus client, ahead of Spring Boot's BOM, and replaces
  `commons-logging` with `jcl-over-slf4j` (ADR-0056 D3).
- **D6 stays:** a release still carries the parent POM, so its repository is complete by itself and
  `check-parent` still compares the bytes. It is no longer the only place a consumer could get the parent.
- **Consequences:** `tools/ci/install-soliscode-parent.sh` and the GitLab jobs that ran it are deleted.
  There is no CI (ADR-0056 D5, amended), and every build resolves the parent like any other dependency.
