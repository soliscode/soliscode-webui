---
paths:
  - "server/**"
  - "**/pom.xml"
  - "config/checkstyle/**"
  - "tools/plugin-template/**"
  - "tools/enforcer-selftest/**"
---

# Server (Java 25, Maven)

Use the system `mvn`, not a wrapper. `mvn verify` runs every gate below, per module.

## The parent build (ADR-0051)

The root POM inherits `com.soliscode:soliscode-parent:1.1.0`, from Maven Central (its guide is
`docs/guide/` in `github.com/soliscode/soliscode-parent`). The parent sets Java 25 and
every gate plugin's version, and runs the gates: Checkstyle `soliscode/checkstyle.xml` on main and test
code, ErrorProne + NullAway on main code, Javadoc (doclint `all`, warnings fail), JaCoCo line coverage,
the enforcer and a licence check. Since 0.1.9 (#354) it also limits every method, in main and test code,
to CyclomaticComplexity 15, NPathComplexity 500 and 200 lines (Checkstyle, at `validate`). It caps each
method's missed complexity at 3 (JaCoCo, at `verify`; a lambda counts as its own method). And it runs
eight shared ArchUnit rules on main classes (`soliscode-architecture`, at `prepare-package`): among them
no package cycles, and JUnit/AssertJ/Mockito only in a test package (`com.soliscode.webui.test..`, where
the TCK lives). None of these can be suppressed. The fix is a smaller method, a test for the missed
branches, or a package move. ArchUnit's version is the parent's; don't manage it here. Since 0.1.13 (#371)
every `.java` file, main and test, starts with the copyright header (Checkstyle `[CopyrightHeader]`),
followed by a blank line by convention; a new file copies both from any other:

```java
/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
```

The year is the project's first, inherited as `inceptionYear`, and never changes. The parent's **gate guard**
(`soliscode-guard*`, at `validate`) fails the build when a child changes a gate, so:

- Never set a gate plugin's version, its dependencies, or a property of the same name
  (`maven-checkstyle-plugin.version`, `error-prone.version`, …) in a webui POM.
- No JaCoCo `includes`/`excludes` anywhere at plugin level, and none in the parent's executions. Generated
  code is left out by package name (`generated`, `artiogen`, `jmh_generated`), which is why buf's Java is
  under `com.soliscode.webui.{protocol,bus}.generated.v1`.
- What webui checks beyond the parent lives in executions whose ids don't start with `soliscode-`:
  `webui-checkstyle`, `webui-branch-coverage`, `webui-enforcer`, `ban-native-deps`,
  `ban-test-frameworks-outside-test-scope`, and ErrorProne on test code in
  `default-testCompile`. Keep their configuration at execution level: plugin-level configuration merges
  into the parent's gate executions too.
- `.errorprone` (an empty file in a module's root) is the parent's trigger for ErrorProne + NullAway on
  main code. Every module with main code has one; a new module needs one (the `webui-require-errorprone`
  execution fails `validate` without it), and JSpecify `@Nullable` where null really flows.
- Every module with main code sets `jacoco.minimum.coverage` (0.80, or a measured floor recorded in its
  POM). There is no default; the guard refuses a module without one.

## Checkstyle (`config/checkstyle/checkstyle.xml`, the `webui-checkstyle` execution)

The parent's `soliscode/checkstyle.xml` runs too (`soliscode-checkstyle`): among others `FinalParameters`,
`ConstantName`, and camelCase test method names (no underscores). webui's own rules:

- `ImportOrder`: `java` → `javax` → `jakarta` → `net` → `org` → `com`; within `com`, `com.fasterxml`
  before `com.soliscode`.
- `HiddenField`: constructor params must not shadow fields; rename them.
- `DeclarationOrder`: static fields before instance fields before methods.
- `LineLength` 120. `FileLength` 2000 (`MetadataValidator` is close to it).
- No `Thread.sleep` in tests.

## Coverage and test-count guards

- JaCoCo: line ≥ `jacoco.minimum.coverage` (the parent's `soliscode-coverage-check`; 0.80 in every
  module); branch ≥ 0.90 in `webui-protocol`, `webui-conflation`, `webui-expr` and `webui-view-engine`
  (webui's `webui-branch-coverage`, `jacoco.branch.min`). The check only sees tests that ran, so a
  single-class run can trip it: run the whole module (`mvn verify -pl <module>`).
- `failIfNoTests` (#215, ADR-0037): a module where no test *executed* fails rather than reporting
  `Tests run: 0`. A module with no tests yet builds with `-DskipTests` or sets
  `<failIfNoTests>false</failIfNoTests>`.
- Selector runs: `-Dtest=X -Dsurefire.failIfNoSpecifiedTests=false` across the reactor also needs
  `-DfailIfNoTests=false`. That works because the value is a root property; a hard-coded
  `<configuration>` would make surefire's printed remedy inert, so keep it a property.

## Enforcer

Dependency convergence (the parent's `soliscode-enforcer`) runs in `mvn verify`. The `ban-native-deps`
execution keeps OSHI/JNA out of every scope but `test` (ADR-0024). After touching that rule, run
`tools/enforcer-selftest/selftest.sh` (after one `mvn verify`; it resolves offline).

Since 0.1.19 the parent also refuses (ADR-0056 D3):
- a version older than a dependency asks for (Rule 5): `slf4j-bom` and
  `prometheus-metrics-bom` are imported before Spring Boot's BOM for it;
- `commons-logging` (Rule 7), which Spring brings: every Spring dependency excludes it, and `jcl-over-slf4j`
  stands in. A new Spring dependency needs the same exclusion;
- JUnit 4, Log4j 1, Joda-Time and the old `javax.*` APIs (Rules 8 to 11), and version ranges (Rule 6).

Jackson 2 is at the parent's `jackson.version` (#372): `jackson-bom` is imported before Spring Boot's BOM, and
`webui-enforcer` fails when core and databind differ. Never set `jackson.version` in a webui POM; it would
override the parent's.

## Licences (ADR-0056 D4)

The parent's gate is the policy, in every `mvn verify`: OSI-approved in every scope, and no strong copyleft at
compile or runtime scope (`soliscode-license-shipped`). webui has no list of its own. A licence the gate
refuses is a matter for soliscode-parent, by the user's decision.

## Integration tests (ADR-0056 D2)

The parent runs the `*IT` classes (`soliscode-integration-test`); never add a Failsafe execution, which would
run them twice. It sets `failIfNoTests` to false, so a module with an `*IT` class turns it back on in that
execution, as the seven that have one do. Integration tests do not count for coverage. `-DskipITs` skips them;
`-DskipTests` alone does not.

## Plugin template gate: `tools/plugin-template/verify.sh`

Run it after changing the MAIN sources of `webui-datasource-spi` or `webui-datasource-tck`. The
template is in no reactor and has no parent by design (it is shaped like an out-of-repo plugin), so
`mvn verify` stays green when those published jars break it (#238).

- It installs the template's four in-repo dependencies from the working tree first. `-am` alone is
  not enough: `webui-plugin-host` is a downstream sibling. If you add a direct dependency to the
  template, add it to the script's list.
- It asserts EXACT executed-test counts and that `subscribedRowsBelongToTheScopeAskedFor` ran. A
  comfortable floor hid a skipped case once. If a kit change legitimately moves a count, check which
  case stopped running before updating the number.
- `--released 0.1.N --repo <url>` builds against a release and asserts every framework artifact
  records the template's repository id, `webui-plugin-release` (#292). On Maven 3.9 that proves `<url>`
  only while no `~/.m2/settings.xml` repository reuses the id (#293); on Maven 3.10 the record,
  `<id>-<sha1(url)>`, binds the URL too (#347).

## Repository facts

- A new module is added to `soliscode.javadoc.site.skippedModules` in the root POM unless it is public API;
  otherwise its Javadoc is published (ADR-0056 D6).
- Kafka tests use Testcontainers `apache/kafka:4.2.1`. Testcontainers is 2.x (#346; 1.x's Docker
  client is refused by Docker 29): modules are `testcontainers-kafka`, `testcontainers-postgresql`,
  `testcontainers-junit-jupiter`, and PostgreSQL is `org.testcontainers.postgresql.PostgreSQLContainer`.
  The `testcontainers-bom` import sits BEFORE `spring-boot-dependencies` in the root POM on purpose
  (#144: first declaration wins, so `testcontainers.version` governs even if Boot's pin drifts). A
  `requireSameVersions` rule fails the build if the group splits.
- Spring Boot 4 splits auto-configuration into per-technology modules (`spring-boot-flyway`,
  `spring-boot-jdbc`, …); a library that needs one must depend on it.
- Every pom's version is `${revision}` (ADR-0043). Sibling dependencies are `${project.version}`,
  never a literal, or a release ships depending on a SNAPSHOT.
- After changing a module a downstream module or test depends on, reinstall it:
  `mvn -o install -pl <module> -DskipTests` (add `-Djacoco.check.skip=true` if no tests run: the coverage
  checks set their own `skip`, so `-Djacoco.skip=true` skips only the agent and the report, and a stale
  `target/jacoco.exec` would still be checked).
- A non-clean package can jar classes an IDE compiled into `target/`; use `clean` when building
  something you will ship or test as an artifact. The same rewrite mid-build shows as JaCoCo "execution
  data … does not match" for every class of a module, failing its line check; rebuild with `clean`.
