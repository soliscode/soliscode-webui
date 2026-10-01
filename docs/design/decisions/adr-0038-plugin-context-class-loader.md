# ADR-0038: the host installs a plugin's own class loader while plugin code runs

**Status**: Accepted
**Amends**: [ADR-0009](adr-0009-unified-datasource-plugin-spi.md) — adds a host obligation to the
plugin contract; nothing in ADR-0009's decision list is reversed
**Issue**: [#221](https://gitlab.com/soliscode/soliscode-webui/-/issues/221)

## Context

A plugin jar is loaded by a child-first class loader of its own, so its bundled libraries cannot collide
with the host's or with another plugin's (plugin-host.md §Discovery). The host's own threads — the
reconcile thread, the per-source scheduler, the command bus — carry the **host's** loader, and nothing in
the server ever touched the thread context class loader. Measured before designing: zero uses of
`setContextClassLoader`/`getContextClassLoader` anywhere under `server/`, and no document under
`docs/design/` mentioned a context class loader at all.

That is fine until a bundled library resolves a class **by name**, because by-name resolution asks the
context loader, which cannot see inside the plugin jar. kafka-clients does it while initialising
`ConsumerConfig`: `sasl.oauthbearer.jwt.retriever.class` is a class-typed config key whose default is a
concrete class name, so the config definition resolves it at `<clinit>` whether or not anyone uses SASL.
Reproduced exactly:

```
java.lang.ExceptionInInitializerError
  at org.apache.kafka.clients.consumer.KafkaConsumer.<init>(KafkaConsumer.java:604)
  at com.soliscode.webui.plugin.kafka.KafkaConsumerPlugin.subscribe(KafkaConsumerPlugin.java:126)
Caused by: ConfigException: Invalid value ...DefaultJwtRetriever for configuration
  sasl.oauthbearer.jwt.retriever.class: Class ... could not be found.
  at org.apache.kafka.clients.consumer.ConsumerConfig.<clinit>(ConsumerConfig.java:678)
```

So `soliscode.kafka-consumer` could not subscribe at all inside the monolith — every attempt after the
first reporting `NoClassDefFoundError: Could not initialize class ConsumerConfig`, the JVM's record of the
failed initialisation. Reachable since #206 made the monolith load plugin jars from a directory.

**The same bug class had already been paid for once, in the plugin.** `SqlPlugin` loads its bundled JDBC
driver with an explicit `Class.forName` because `DriverManager`'s `ServiceLoader` scan cannot see it under
isolation (#46). That precedent is why this ADR exists: "every plugin author rediscovers it" was the
status quo, and the host is the component that owns the threads.

### Three facts established by measurement, not argument

- A virtual thread from `Executors.newVirtualThreadPerTaskExecutor()` **inherits its submitter's** context
  loader. So the Kafka poll loop, which the plugin hands to `ctx.scheduler().execute(...)` from inside
  `subscribe`, needs nothing of its own once `subscribe` is right.
- A `ScheduledThreadPoolExecutor` thread inherits the loader of whichever thread **grew the pool** and
  keeps it for every later task, whoever submitted it. So periodic plugin work — `SqlPlugin`'s poll,
  `SystemInfoPlugin`'s sweep — ran under a loader decided by pool-growth order.
- The per-source scheduler carries **both** plugin tasks and host tasks.

## Decision

### 1. Plugin code runs with the plugin's own loader installed as the context loader

The host installs it at every crossing and restores the caller's afterwards. The guarantee is the host's,
stated in plugin-spi.md, so a plugin author does not have to know it exists.

**The whole region in which plugin code runs**, not merely the SPI call: an object a plugin *returns* is
also its code. The host wraps the `SnapshotResult` block — `rows()`, draining the iterator, `close()` —
and `Subscription.close()`, which for the Kafka source closes the very consumer whose construction was the
defect. Construction is a crossing too, and a separate one: the discovery probe reaches the plugin through
`DiscoveredPlugin.construct` directly rather than through `newInstance()`.

### 2. Host code a plugin calls returns to the HOST's loader

The inbound edge, and it is what keeps this change additive rather than ambient. A plugin's delivery
thread carries the plugin's loader, so without this edge every `SubscriptionListener.onRecord` — and the
ingest, conflation, transport and view-engine work behind it, and in the monolith Spring and Jackson —
would run under a plugin's loader, where today it runs under the host's. Closed at four places: the
listener handed to `subscribe`, `CommandCallback`'s terminals, `PluginContext.invalidate`, and the
notification raiser.

`invalidate` is the one that made this mandatory rather than tidy. It reaches
`SourceRuntime`'s `scheduler.schedule(this::trailingRead, …)` — a **host** task submitted from a plugin
thread — so with the outbound edge alone, a plugin's loader would ride into host read and publish work.

### 3. A scheduled task runs under the context loader its submitter had

Captured at submit time by the `Scheduler` implementation, which makes the pooled-timer case deterministic
instead of ordering-dependent. Submitter-relative is only a correct rule **because §2 closes the inbound
edge**: with both edges in place, host code always submits under the host's loader and plugin code always
under the plugin's, and the scheduler needs to know nothing about which is which.

The requirement belongs on `Scheduler`'s javadoc, binding implementors, rather than only on
`VirtualThreadScheduler` — there are several `Scheduler` implementations and the rest are test doubles.

### 4. The mechanism is per-call, not a wrapped instance

A `Proxy` returned from `DiscoveredPlugin.newInstance()` would have covered every crossing from one place,
including the one outside the plugin-host module, and was the first design. It is wrong here:

- The host asks **"does this plugin override that SPI default?"** in four places
  (`DefaultPluginHost` ×3 and the TCK). A proxy declares every interface method concretely, so
  `isDefault()` is always false and a proxied instance answers "overrides everything" — inverting
  `signalsRelease`, `answersScopeRefusals` and `refuseUnwidenedPlugin`. All four read the *class* from the
  registry today and so would have survived, but a one-line refactor to the instance would silently
  invert them.
- `DiscoveredPluginTest` pins that `asDataSource()` returns the concrete object, and `activePlugin()` is a
  **public** host accessor whose result is legitimately cast to a concrete plugin type.
- `getInterfaces()` returns only directly-implemented interfaces, so a plugin extending an abstract base
  would yield a proxy failing `asDataSource()`'s cast; and `Proxy` routes `equals` to the handler, so a
  blindly-delegating handler makes `proxy.equals(proxy)` false.

The cost of per-call wrapping is **an enumeration nothing enforces**. A test narrows that rather than
removing it: a plugin that reports its own context loader from every SPI method, redefined in a loader of
its own and driven through the real host, asserting that no crossing it reaches saw the wrong loader. It
found the construction crossing on its first run — absent from the enumeration the fix was written from.

**It covers eight of the fourteen crossings**, which is the honest number: construction, `init`, `start`,
`health`, `subscribe`, a task the plugin submits from inside `subscribe`, `Subscription.close` and
`stop`. `snapshot` and `scopeReleased` need a pull table, `refuseScope` a scoped one, `reconfigure` a
config patch, `execute` a command route, and `params` lives in another module. Those six are wrapped and
reviewed, not pinned. Stated because the first draft of this ADR said the enumeration was discharged,
which the Codex MR review correctly called an overclaim: a test that drives a subset cannot stand in for
one that drives all of it, however well the subset is asserted.

## What this does NOT fix

- **Resources are still host-first.** `ChildFirstClassLoader` overrides `getResources` only for
  `META-INF/services/` and does not override `getResource` at all. So `ServiceLoader` through the context
  loader now works, but a library resolving a *resource* by name — Logback's configuration lookup, Spring's
  `AutoConfiguration.imports`, any property file — still gets the host's copy first. The guarantee is
  about **class-by-name resolution**; resource shadowing remains the plugin author's problem.
- **One-shot static initialisers and caller-loader checks.** The host guarantees the loader *at the moment
  of the call*. `DriverManager.loadInitialDrivers()` runs once at `DriverManager` class-init — in the
  monolith, at boot via Flyway/Hikari, long before any `init` — and `getConnection` filters registered
  drivers by the **caller's** loader rather than the context loader. So **`SqlPlugin`'s explicit
  `Class.forName` stays**; this ADR does not make it redundant, and removing it would re-break
  `SqlPluginIsolatedSmokeIT`.
- **`Scheduler.threadFactory()`** (ADR-0036 §4, unshipped): a thread the plugin creates from a host factory
  carries whatever the factory's creating thread had. That slice owes it the plugin's loader.

## Consequences

- No SPI version bump. The guarantee is host→plugin behaviour with no new method, so the plugin→host
  `NoSuchMethodError` hazard that governs `HostSpi.VERSION` does not apply and it stays `0.5.0`.
- A behavioural change on the delivery path, made deliberately invisible: §2 means host code keeps the
  loader it has today, at a cost of two thread-field writes per delivery.
- The install is always restored in a `finally`, and the scheduler's captured loader dies with the
  per-source scheduler that `close()` shuts down — so this adds no new classloader-retirement pin beyond
  those R13 already names.
- `plugin-host.md` gains the host-side guarantee beside the isolation spec it belongs to; `plugin-spi.md`
  gains it in the threading contract, where plugin authors read what the host promises.

## Alternatives considered

- **Fix it in `KafkaConsumerPlugin` only.** Smallest possible change, and the precedent `SqlPlugin` set.
  Rejected: it leaves the class open for every other plugin, including the first external consumer's,
  which embeds Chronicle Queue and Agrona; and a container that owns the threads is the component that can
  make the guarantee once.
- **Wrap the instance** (§4).
- **Make the per-source scheduler always install the plugin's loader**, rather than capturing the
  submitter's. Deterministic, but it deliberately puts a plugin's loader on host tasks that share that
  scheduler — which is the thing §2 exists to prevent.
