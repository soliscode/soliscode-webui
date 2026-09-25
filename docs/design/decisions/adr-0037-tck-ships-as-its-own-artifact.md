# ADR-0037: the plugin TCK ships as its own artifact

**Status**: Accepted
**Amends**: [ADR-0009](adr-0009-unified-datasource-plugin-spi.md) — strikes "a plugin TCK ships inside
`webui-datasource-spi`" from its decision list
**Issue**: [#214](https://gitlab.com/soliscode/soliscode-webui/-/issues/214)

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
  (`ban-test-frameworks.skip`, default false). Having exactly one named, justified place that carries a
  test framework is what lets the rule be absolute everywhere else. Before this there were two, and they
  handed it to everybody.
- **The kit's self-tests move with it.** `webui-datasource-spi` cannot depend on the TCK module even at
  test scope — Maven rejects reactor cycles regardless of scope — and they belong there anyway: a test
  proving the kit passes a conformant plugin is a test *of the kit*.
- **The package does not change.** Consumers still import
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
- The module's coverage gate is skipped. A conformance kit's ratio measures which capabilities its
  reference doubles happen to declare, not how well it is tested, and it *drops every time the kit gains a
  case* — a gate that penalises extending the kit. Precedent: `webui-transport-spi` does the same for its
  contract suite. Its four self-tests are what actually hold it.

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
