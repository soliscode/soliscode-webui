# ADR-0037: the plugin TCK ships as its own artifact

**Status**: Accepted. **Amended 2026-11-17** (#355): the package becomes `com.soliscode.webui.test.datasource`
(see the amendment). **Amended 2026-12-28** (#398): the transport suite gets the same treatment, as
`webui-transport-tck`.
**Amends**: [ADR-0009](adr-0009-unified-datasource-plugin-spi.md) — strikes "a plugin TCK ships inside
`webui-datasource-spi`" from its decision list
**Issue**: [#214](https://github.com/soliscode/soliscode-webui/issues/214)

## Context

ADR-0009 put the conformance kit inside `webui-datasource-spi`, published as that module's **test-jar**.
That is a natural place for it and it worked for a year. It has one property nobody had cause to notice
until an out-of-repo consumer appeared: **a test-jar does not carry test-scoped dependencies.**

So the only way to hand JUnit to the kit's consumers was to declare JUnit at **compile** scope on the SPI
— which handed it to every consumer of the SPI's *main* artifact too. A plugin author writing
`implements DataSourcePlugin` found `@Test` on their production classpath with no indication why.

The leak cost this repo nothing, which is why it lasted: all nine in-repo consumers declared JUnit
themselves, and Maven's nearest-definition-wins then suppresses the transitive edge entirely. The only
victim was outside, where nobody had built anything yet (#213).

#213 moved JUnit to `test` scope. That removed the leak and replaced it with something worse for the same
audience: **a TCK subclass imports no JUnit type of its own** — everything comes from the abstract base —
so without JUnit declared it still *compiles*, surefire finds no engine, and the build is green with
`Tests run: 0` and the conformance kit never run. A silent pass is worse than a loud leak.

## Decision

**The TCK ships as `com.soliscode.webui:webui-datasource-tck`, an ordinary jar, carrying
`junit-jupiter` at compile scope.** `webui-datasource-spi` publishes no test-jar.

An ordinary jar *can* carry compile-scope dependencies. So the hand-off that compile scope existed for is
kept — add the kit at test scope and a working API and engine come with it — while the SPI's main artifact
carries no test framework. The trade-off #213 had to document simply stops existing.

Three consequences are part of the decision, not side effects:

- **`webui-datasource-tck` is the one module exempt from `ban-test-frameworks-outside-test-scope`**
  (two since #398: see the last amendment)
  (`ban-test-frameworks.skip`, default false). Having exactly one named, justified place that carries a
  test framework is what lets the rule be absolute everywhere else. Before this there were two, and they
  handed it to everybody.
- **The kit's self-tests move with it.** `webui-datasource-spi` cannot depend on the TCK module even at
  test scope — Maven rejects reactor cycles regardless of scope — and they belong there anyway: a test
  proving the kit passes a conformant plugin is a test *of the kit*.
- **The package does not change.** *(Reversed 2026-11-17, #355: see the amendment.)* Consumers still import
  `com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck`; migrating is a coordinate swap in
  one POM, not a source edit.

## Consequences

- One new published coordinate, one removed. Both are hard to reverse once anything outside the repo
  resolves them, which is why this is an ADR rather than a refactor.
- **Deleting the test-jar is part of the decision, not cleanup.** Keeping the execution would publish a
  jar holding the SPI's six unrelated unit tests and *no* `AbstractDataSourcePluginTck`, so an unmigrated
  consumer either fails to compile or goes green with `Tests run: 0`. **A half-empty kit is more dangerous
  than a missing one** — #213's failure mode resurrected as a compatibility shim.
- **In-repo consumers gain a guard out-of-repo ones do not.** Because the enforcer rule is inherited,
  a module that declares the TCK without `<scope>test</scope>` gets compile-scope JUnit transitively and
  *fails to build*. Outside the repo there is no such check, and a plain jar dependency defaults to
  compile where the old `<type>test-jar</type>` made a missing scope conspicuous — so `docs/consuming/`
  states the scope loudly.
- **The layering rules gain an exception, written down.** `docs/design/modules/README.md` rule 1
  enumerates SPI modules by name and says their external surface is "JDK + jakarta only"; rule 4 says
  plugin modules depend on `webui-datasource-spi` only. Both are amended rather than quietly broken.
- ~~The module's coverage gate is skipped.~~ **Corrected (#216): it is not, and deliberately so.** The
  reasoning above — that a conformance kit's ratio measures which capabilities its reference doubles
  declare rather than how well it is tested, and drops every time the kit gains a case — was a
  forward-looking hypothesis, and `webui-datasource-tck/pom.xml` records that measurement refuted it: the
  module clears the floor at LINE 0.8252 (288/349), 2.5 points of margin. Switching a gate off on day one
  would mean never hearing about the exact regression the hypothesis worries about, so the gate stays and
  the POM says to lower `jacoco.minimum.coverage` *there* with a measured number if it ever bites.
  `webui-transport-spi` did skip jacoco for its contract suite (until ADR-0051 D5 removed the skip), so the precedent cited was real — it just
  was not followed here, and this bullet described the draft rather than what shipped.

## Alternatives considered

- **Leave JUnit at compile scope on the SPI.** The status quo before #213, and the leak is real: it
  reaches production classpaths of plugins that never run the kit.
- **Leave it at test scope and document the silent failure.** What #213 shipped. Documentation is the
  weaker half of an answer whose failure mode is *a green build*.
- **`<optional>true</optional>` on the SPI's JUnit.** Non-transitive, so the kit's consumers get nothing —
  the silent failure again, with an extra keyword.
- **Give `webui-transport-spi` the same treatment now.** Its contract suite has the identical shape, but
  both its consumers are in-reactor, it is an internal bus abstraction (ADR-0003), and no external author
  is asked to run it — so the hazard has no reachable victim today. Deferred with the reason recorded
  (#216), not overlooked.

  **Resolved (#216): declined, and the deferral is stronger than it was.** The reason recorded above was
  about *audience* — no reachable victim. Measurement upgraded it to a statement about *reachability*:
  in this reactor there is no silent-zero path left for the transport contract suite. Every branch is
  loud. Declaring only `junit-jupiter-api` still runs the suite, because Surefire 3.5.4 at default
  settings resolves a matching engine itself; `junit-platform-commons` alone fails loudly, at test
  compilation or at engine discovery depending on whether stale test classes are present; excluding the
  engine
  through Surefire gives `Tests run: 0` and then fails on `failIfNoTests` (#215); and removing JUnit from
  either consumer is a *compile* error, because sibling test classes there import `org.junit` directly
  (3 of `webui-transport-inproc`'s 5 test-tree files, 14 of `webui-transport-kafka`'s 15 — that 14
  includes `KafkaTransportContractTest` itself, which names `@Tag`). The case where the
  subclass is a module's *only* test — where that compile error does not arise — is exactly the case
  `failIfNoTests` catches, since the module's executed count is zero. The two guards are complementary
  and for **today's two consumers** they are exhaustive.

  They are not a general partition, and the gap is worth naming because it is where this decision would
  stop holding: the compile-error branch needs a sibling that imports **Jupiter**. A consumer whose
  other tests ran on a different engine — jqwik, which this repo already uses in `webui-conflation`,
  `webui-view-engine` and `webui-common` — would compile with Jupiter absent and keep the module's
  executed count nonzero, so `failIfNoTests` would stay quiet while the inherited Jupiter suite
  vanished. Neither transport consumer has a jqwik import today.

  So a second published coordinate is not bought by anything: this SPI has no out-of-repo audience to
  hand an engine to, which is the entire benefit compile scope confers. The structural shape remains
  (test-jar + a subclass naming no JUnit type), so this is a decision about the current reactor, not a
  permanent one. **Revisit when any of these becomes true**, each checkable rather than a matter of
  judgement:

  1. a consumer of the `webui-transport-spi` test-jar has **no direct `org.junit.jupiter` import in its
     own test tree** (then removing Jupiter stops being a compile error);
  2. a consumer's non-Jupiter tests can hold its executed count above zero (then `failIfNoTests` stops
     firing) — the jqwik shape above;
  3. a transport is implemented **outside this reactor** (then the audience changes, and none of our
     build config reaches it).

  The fix for all three is the one designed in this ADR, applied to `webui-transport-spi`.

## Amendment (2026-11-17, #355): the TCK's package becomes `com.soliscode.webui.test.datasource`

"The package does not change" (Decision) is reversed. soliscode-parent 0.1.9's architecture gate
(`noTestCodeInMain`) refuses main code that uses JUnit, AssertJ or Mockito, except in a **test package**:
one whose first part after `com.soliscode` is `test`, or whose second part is (`com.soliscode.<library>.test..`;
soliscode-parent's build-and-test.md, "Test packages"). The kit's main classes are JUnit tests by design, and
`com.soliscode.webui.datasource.spi.tck` is not a test package: 113 findings, all in
`AbstractDataSourcePluginTck` (73) and `AbstractActionPluginTck` (40), on `a60b52e1` (#354's parent bump),
`surefire:test@soliscode-architecture` in `webui-datasource-tck`. The gate has no suppression, so the
package moves.

**`com.soliscode.webui.datasource.spi.tck` → `com.soliscode.webui.test.datasource`.** All five main classes
move (`AbstractDataSourcePluginTck`, `AbstractActionPluginTck`, `RecordingListener`,
`ConcurrencyDetectingListener`, `TckCommandCallback`). The name says which contract the kit tests, as the
artifact's does (`webui-datasource-tck`), so a kit for another contract, such as the transport SPI's
contract test ADR-0037 already considers, takes `com.soliscode.webui.test.transport` rather than sharing a
package. The artifact keeps its coordinates and its one exemption from
`ban-test-frameworks-outside-test-scope`; both are keyed on the module, not the package.

**What breaks: the imports of each TCK subclass.** A plugin's conformance test changes
`import com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck;` to
`import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;`. That is test code, never in a
plugin jar, so no built plugin is affected; only the next build of its tests is. In this repository
(`git grep -l "datasource\.spi\.tck" -- '*.java'`): eleven `*TckTest` classes in the plugin modules
(filesystem 1, simulator 6, system 1, kafka 1, rest 1, sql 1), the two in `tools/plugin-template`, and the
kit's own self-tests and fakes, which stay in `com.soliscode.webui.datasource.spi` under `src/test` (the gate
does not read test code) and change only their imports. Outside it, one TCK subclass in each sibling repo
(`VenueDataSourcePluginTckTest`, `SimulatorDataSourcePluginTckTest`), migrated under soliscode-market#408 and
soliscode-simulator#135 with the action SPI change (ADR-0029's last amendment).

**Rejected: a name under `…datasource.spi`.** The gate's test-package shape is fixed by the parent, and
`com.soliscode.webui.datasource.spi.test.tck` is not a test package (its second part is `datasource`).

## Amendment (2026-12-28, #398): the transport suite ships as `webui-transport-tck`

"Give `webui-transport-spi` the same treatment now" was declined (#216) because nothing was bought by a second
artifact. None of its three conditions to revisit has come true; a fourth reason has.
`scripts/publish-javadoc.sh` (ADR-0056 D6) builds the site with `package site`, and the aggregate Javadoc there
resolves every module's test dependencies from the repositories. The transports' dependency on
`webui-transport-spi:jar:tests` is in none of them, so the build fails, whether or not the transport modules are left out of the
site (measured on parent 1.1.0). With no test-jar in the reactor it succeeds.

- `webui-transport-tck` holds the suite in `src/main`, as `com.soliscode.webui.test.transport.AbstractTransportTck`
  (it was `com.soliscode.webui.transport.contract.AbstractTransportContractTest`), with `junit-jupiter` at
  compile scope. `webui-transport-spi` publishes no test-jar.
- **Two modules are now exempt** from `ban-test-frameworks-outside-test-scope`, and from the suppression that
  lets main code call `Thread.sleep`. Both are test kits, each named.
- The kit tests itself against a small `ReferenceTransport` in its own test tree, since `webui-transport-inproc`
  depends on the kit. `TransportTckDetectsFaultsTest` breaks that transport six ways and checks that the kit
  fails each.
- The BOM manages it. It has no user outside the reactor today, so the change breaks nobody known.
