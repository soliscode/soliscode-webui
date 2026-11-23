# Plugin template

A standalone Maven project that builds a discoverable SolisCode WebUI data-source plugin jar. Copy the
directory, rename the group/artifact and the `com.example.webuiplugin` package, and start from the two
plugin classes.

```
mvn verify
```

Prerequisite: the SPI, the TCK (`webui-datasource-tck`) and `webui-plugin-host` must resolve: from a
release (`-Dwebui.version=0.1.N`, with the release repository set up as
[Installation](../../docs/user-guide/getting-started/installation.md) says), or from a build
of the framework repo ([From source](../../docs/user-guide/getting-started/installation.md#from-source)). [First steps](../../docs/user-guide/getting-started/first-steps.md)
builds this template against a release and runs it.

## What is in here

| file | why |
|---|---|
| `AdminServicePlugin` | the **pull** shape — implement `snapshot` and nothing else; the host drives the cadence and diffs the answers |
| `FixMarketDataPlugin` | the **push** shape — a duty cycle on the host's scheduler, with the threading decision stated at the top of the file |
| `AdminServicePluginTckTest`, `FixMarketDataPluginTckTest` | the conformance kit, subclassed for **both** plugins on purpose |
| `PluginPackagingIT` | runs the host's real `PluginDiscovery` over the built jar |

## It inherits nothing, and nothing builds it

**No parent POM.** That is deliberate: a module outside the framework tree that inherits
`webui-parent` resolves a *stale* parent from `~/.m2` and builds against it silently. It is also why
this directory is not a module of the framework's reactor — nothing in the repo's build compiles it.

The cost of that is real: **two couplings here will rot with nobody watching.**

- `<solis.spi.version>` in `pom.xml` and the `Version.of(...)` constants in both plugin classes are
  pinned to an SPI version: 0.5.0, while the host is at 0.6.0 since #318 (`ANY_PARAM`), which the
  template does not use. ADR-0036's §4 slice takes the next minor.
  The load policy keeps an older *plugin* working — same major, host minor ≥ plugin minor — so this
  goes stale rather than breaking, and the comment goes wrong before the build does.
- Both plugins call the canonical 8-argument `PluginDescriptor` constructor. That record grows
  components additively by design, and the next one breaks this template.

If you change `HostSpi.VERSION` or `PluginDescriptor`, build this directory once by hand.

## Two things it teaches on purpose

**The push plugin delivers.** A `subscribe` that emits nothing makes the whole TCK pass while testing
nothing — so the duty cycle here publishes a synthetic record. Replace the body, not the shape.

**Read the skip count.** Most TCK cases are gated on the `SUBSCRIBE` capability, so the pull-only
plugin runs 3 of 17 and skips 14. A kit that skips the case you care about looks exactly like one that
passes it. (`AdminServicePluginTckTest` deliberately leaves `providesSnapshot()` off — read its comment
before turning it on.)

**Scope your tables with `scopeParams()`.** `FixMarketDataPluginTckTest` shows it. Since **#209** the kit
calls the scoped `subscribe` the host actually calls, so a parameterised source is tested as it runs — but
only if your source actually **requires** the param. `FixMarketDataPlugin` throws without its `symbol`
for that reason: with a fallback, the suite passes identically whether the scope is carried or dropped,
and the override teaches nothing.
