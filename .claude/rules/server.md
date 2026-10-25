---
paths:
  - "server/**"
  - "**/pom.xml"
  - "config/checkstyle/**"
  - "tools/plugin-template/**"
  - "tools/enforcer-selftest/**"
  - "tools/license-check/**"
---

# Server (Java 25, Maven)

Use the system `mvn`, not a wrapper. `mvn verify` runs every gate below, per module.

## Checkstyle (`config/checkstyle/checkstyle.xml`)

- `ImportOrder`: `java` → `javax` → `jakarta` → `net` → `org` → `com`; within `com`, `com.fasterxml`
  before `com.soliscode`.
- `HiddenField`: constructor params must not shadow fields; rename them.
- `DeclarationOrder`: static fields before instance fields before methods.
- `LineLength` 120. `FileLength` 2000 (`MetadataValidator` is close to it).
- No `Thread.sleep` in tests.

## Coverage and test-count guards

- JaCoCo: line ≥ 0.80 everywhere; branch ≥ 0.90 in `webui-protocol`, `webui-conflation`,
  `webui-view-engine`. The check only sees tests that ran, so a single-class run can trip it: run the
  whole module (`mvn verify -pl <module>`).
- `failIfNoTests` (#215, ADR-0037): a module where no test *executed* fails rather than reporting
  `Tests run: 0`. A module with no tests yet builds with `-DskipTests` or sets
  `<failIfNoTests>false</failIfNoTests>`.
- Selector runs: `-Dtest=X -Dsurefire.failIfNoSpecifiedTests=false` across the reactor also needs
  `-DfailIfNoTests=false`. That works because the value is a root property; a hard-coded
  `<configuration>` would make surefire's printed remedy inert, so keep it a property.

## Enforcer

Dependency convergence runs in `mvn verify`. The `ban-native-deps` execution keeps OSHI/JNA out of
every scope but `test` (ADR-0024). After touching that rule, run `tools/enforcer-selftest/selftest.sh`
(after one `mvn verify`; it resolves offline). The license policy is separate:
`mvn -P license-check verify`.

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
  records the template's repository id, `webui-plugin-release` (#292). That proves `<url>` only while
  no `~/.m2/settings.xml` repository reuses the id (#293).

## Repository facts

- Kafka tests use Testcontainers `apache/kafka:4.2.1`. The `testcontainers-bom` import sits BEFORE
  `spring-boot-dependencies` in the root POM on purpose (#144: first declaration wins, and Boot pins a
  2.x without our per-technology modules). A `requireSameVersions` rule fails the build if they split.
- Spring Boot 4 splits auto-configuration into per-technology modules (`spring-boot-flyway`,
  `spring-boot-jdbc`, …); a library that needs one must depend on it.
- Every pom's version is `${revision}` (ADR-0043). Sibling dependencies are `${project.version}`,
  never a literal, or a release ships depending on a SNAPSHOT.
- After changing a module a downstream module or test depends on, reinstall it:
  `mvn -o install -pl <module> -DskipTests` (add `-Djacoco.skip=true` if no tests run).
- A non-clean package can jar classes an IDE compiled into `target/`; use `clean` when building
  something you will ship or test as an artifact.
