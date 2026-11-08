# ADR-0036 — Plugin threading: what the rule protects, and what a thread-owning library may do

**Status**: Proposed
**Fixes**: #207 (a threading rule asserted in seven places, enforced in none, and already broken by a
bundled plugin)
**Amends**: [ADR-0009](adr-0009-unified-datasource-plugin-spi.md) — strikes "plugins never create raw
threads" from its decision list
**Relates**: [ADR-0021](adr-0021-dynamic-loadability-hot-deployment.md) (retirement; R13's prevention column
rests on the struck bullet), [ADR-0024](adr-0024-oshi-demo-system-source.md) (native deps),
[ADR-0035](adr-0035-parameterised-subscriptions.md) (slice 9's close-path argument rests on it too)
**Date**: 2026-09-24

## Context

`plugin-spi.md` says, without qualification:

> **Threading contract.** Plugins create **no raw threads, executors, or timers** — all work runs via
> `ctx.scheduler()` (virtual threads, host-owned, instrumented, and drainable at `stop`).

The same sentence appears in `Scheduler`'s javadoc, `adr-0009:33`, `06-backend-architecture.md:63`,
`dynamic-loading.md:118`, R13's prevention column in the risk register, and — load-bearingly —
inside ADR-0035 slice 9's argument for why `SourceRuntime.close()` need not signal `scopeReleased`.

### The rule is already broken, by a bundled plugin, on the shape the first consumer needs

`RestPlugin.start()` builds a JDK `HttpClient`; `stop()` calls `http.close()`, and the plugin's own
comment says what that means: *"shuts down the client's connection pool / threads"*. An `HttpClient`
runs a selector thread and a worker pool. That is a self-driving, thread-owning library, constructed
in a plugin lifecycle method, in this repo, today.

**An earlier draft of this ADR asserted the opposite** — that no plugin here had ever wrapped such a
library — after reading `webui-plugin-kafka` and `webui-plugin-sql` and not opening
`webui-plugin-rest`. That error is recorded rather than quietly fixed because it is evidence for the
decision: a rule with seven assertions, no test, and a counterexample in the tree is one that a
careful reader can get wrong.

`webui-plugin-kafka` and `webui-plugin-sql` do comply, and both do so by choosing a usage rather than
by solving anything — a `KafkaConsumer` is polled, and the SQL plugin takes a connection per operation
with no pool. Those are the two shapes where compliance is free.

### Three facts, established rather than assumed

- **The rule is not enforced.** `plugin-spi.md`'s TCK outline claims "no raw threads created (asserted
  via thread-factory interception)". `AbstractDataSourcePluginTck` contains no such assertion.
- **`stop()` can be interrupted in the middle of its own shutdown.** `SourceSupervisor.stopInstance`
  runs `stop()` fire-and-forget **on the source's own scheduler**, and `SourceController.close()` then
  closes that scheduler — `shutdownNow()` on both executors. `SupervisionConfig` carries only
  `healthPollInterval`; `runActions`' STOPPED case fences nothing by design. So `RestPlugin`'s
  `http.close()` can be interrupted mid-shutdown today, and nothing reports it.
- **The compliant path is partly missing and partly already present.** `Scheduler` exposes no
  `ThreadFactory`, so a library that starts its own threads from one cannot be given host threads. But
  `Scheduler.execute(Runnable)` has `Executor.execute(Runnable)`'s signature, so
  `ctx.scheduler()::execute` **is** an `Executor` today — the common case needs nothing added.

## Decision

### 1. The rule is restated as the properties it protects, and property 2 matches `Plugin.stop()`

Thread-counting was never the point. A plugin satisfies the threading contract when:

1. **`stop()` returns within its deadline** (§3), so supervision is not stalled;
2. **delivery ceases promptly after `stop()` and never resumes** — not "nothing after `stop()`
   returns". `Plugin.stop()` is explicit that stop *"need not be synchronous with respect to an
   already in-flight callback"* and that *"listener fencing is the strict cutoff"*, and
   `ScheduledHandle.cancel()` is non-interrupting by design. An earlier draft reversed this and then
   nominated a TCK case that implements the original rule, which would have been a check that cannot
   fail;
3. **what the plugin started, the plugin can end** — by the host where the host owns it, by the plugin
   otherwise.

**Property 2 per capability**, because "delivery" means three different things and only one of them
had a contract:

| capability | what `stop()` owes |
|---|---|
| SUBSCRIBE | no further `SubscriptionListener` call resumes after quiescence |
| QUERY | every outstanding `QueryCursor` behaves **as if cancelled** — `nextPage()` finishes promptly and yields no further rows |
| COMMAND | an in-flight command still receives **one terminal** `CommandCallback` outcome — a rejection, not silence, because the callback's exactly-one-terminal rule has no "never" |

The QUERY row is a **new** obligation, not a restatement: `QueryCursor`'s javadoc states that property of
`cancel()`, which is a different operation invoked by a different party, and says nothing about a cursor
the host has not cancelled. An earlier draft of §6 cited it as though it already covered `stop()`.
`QueryCursor`'s javadoc is amended to carry the `stop()` half. The COMMAND row is a decision rather
than an inference — `CommandCallback` only says the host ignores late calls and the plugin must stop
the underlying work promptly. (#316 makes "ignores" precise: the ROUTER drops a terminal after its
deadline, while the adapter-side bridge keeps no deadline and still acts on a late result, running its
`refreshes`; `CommandCallback`'s javadoc now says so. The obligation to stop the work is unchanged.)

The absolute sentence is replaced by these three in all seven places, and by the preference order
below, which is advice rather than prohibition.

### 2. Preferred: drive the library's duty cycle from `ctx.scheduler()`

Where a library is polled rather than self-driving, the plugin owns the loop and the host owns the
thread — `webui-plugin-kafka`'s shape, and the default answer. Where a library takes an `Executor`,
`ctx.scheduler()::execute` already satisfies it with no SPI change.

Choosing a polled usage over a threaded one is part of designing a source, not a constraint applied
afterwards.

### 3. `stop()` gets a window it can use — and this is the first slice

`SourceSupervisor.stopInstance` keeps returning immediately; the wait lives in
**`SourceController.close()`**, between `supervisor.stop()` and `scheduler.close()`, on a handle the
supervisor now returns. It cannot live in `stopInstance`: all three of its call sites hold the
supervisor's monitor, whose javadoc states that *"no SPI call ever blocks the monitor"*, and
`supervisor.state()` is `synchronized` and read by the public `status()` — a wait there would block a
status poll for the deadline, per source.

- **Default 5s**, in `SupervisionConfig`, whose javadoc already names this work
  (*"graceful drain-with-deadline at host shutdown lands with the host lifecycle slice"*) and is
  updated to say it landed. It is not the only place the deadline is already assumed to exist:
  `Plugin.stop()`'s own javadoc says *"Idempotent; the host enforces a deadline"* — false today — and
  `FakeScheduler`'s javadoc names *"the bounded `stop`"* and *"the supervisor's stop-deadline path"*.
  Three more assertions of a thing nothing implements.
- **ONE budget, decaying, not one per step.** The deadline starts at `supervisor.stop()` and is passed
  into `scheduler.close()`, so §4's join gets whatever remains — possibly **zero**, in which case its
  threads are interrupted and not joined. That is the honest behaviour and is stated rather than
  discovered: a plugin that burns the whole window on `stop()` has spent the budget the join would
  have used. A second budget would make the per-source worst case 10s and falsify the host bound
  below.
- **The resulting `close()` order, in full**, because the invariant is easy to lose:
  `publishStale(); supervisor.stop() → handle; runtime.close(); lease.close(); await(handle, budget);
  scheduler.close()`. `runtime.close()` staying **ahead of** `lease.close()` is the invariant, not an
  accident of the old order: it deregisters the snapshot providers, which exists to *"stop this host
  from serving snapshots the instant it loses the lease"*. Releasing the lease first and waiting after
  would let a standby hold it while this member still answers snapshots from cache for the whole
  window — epoch-fenced for a requester that has learned of the handoff, and stale rows for one that
  has not.
- **The lease is released before the wait**, for the same reason inverted: holding it across a 5s
  drain extends the singleton handoff gap by the deadline on every graceful stop. Its current position
  after `supervisor.stop()` exists so a standby acquires only once this member has stepped down, and
  that is satisfied by `publishStale()` plus the deactivate, both of which precede it.
- **`stepDown()` gets no wait.** It is the other `supervisor.stop()` caller and does not close the
  scheduler, so there is nothing for a wait to protect. Said here so it is not added at both sites.
- **Host shutdown is bounded once, not per source.** `DefaultPluginHost.close()` closes controllers
  serially on the caller's thread; N sources × 5s *reaches* Spring Boot's 30s shutdown phase at six
  sources and exceeds it at seven. Controllers close concurrently under **one shared deadline**, which
  is the shape `runActions` already uses for the same reason. That shared deadline **is** the stop
  deadline, not a second host-shutdown number — the closes are concurrent, so one budget bounds them
  all, and a separate one would reintroduce exactly the additive arithmetic the single-budget rule
  above rejects.
- **An overrun is observable.** A `WARNING` naming the source whose `stop()` exceeded the budget, plus
  a counter kept on the same terms as `ThrottleMetrics` — an `AtomicLong` a Micrometer binding reads
  once observability lands, which is to say **no operator can see the counter yet**, and the log is
  what they have. (An earlier draft proposed putting this on a `plugin.<id>.*` metric namespace;
  `PluginContext` has no `metrics()` — it is named in its javadoc as future work, and no plugin metric
  namespace exists anywhere in the host.) This is what §5 relies on when it drops `ownsThreads()`.
- **`Scheduler` gains a stated requirement, binding IMPLEMENTORS and not plugins**: `execute` must not
  be starved by a task that waits on another `execute` task. No plugin implements `Scheduler`, so this
  adds no plugin-facing surface; there are **eight** implementations in the tree and the survey matters
  because three of them need an answer (an earlier draft of this list counted eight and then described
  seven — `RefusingScheduler` was the one missing, and it is the one that refuses `execute`):
  - `VirtualThreadScheduler` (the reference) satisfies it — unbounded thread-per-task.
  - `InlineScheduler` (`ScopeStateTest`) violates it by construction: `execute` runs on the caller's
    thread, so a task waiting on another deadlocks immediately. Its own javadoc calls it *"the worst
    case for ordering"*; it is deliberately degenerate and must simply not be used to drive a stop.
  - **`FakeScheduler`** — the double `SourceSupervisorTest` drives — **drops** the task in its
    non-inline mode rather than deferring it, precisely to *"simulate a hung stop that the supervisor
    must abandon at its deadline"*. A §3 wait on a handle for a dropped task never completes, so every
    existing hung-stop test would burn the full deadline. It needs a deferring mode so the wait can be
    driven deterministically, and that is part of this slice rather than a consequence of it.
  - **`RefusingScheduler`** (`ManualRefreshTest.java:291`) delegates until a test arms it, then throws
    `RejectedExecutionException` from `execute` — *"a source closing underneath an ask"*. §3 routes
    `stop()` through `scheduler.execute` and then awaits a handle for it, so a **rejected stop task is
    a case §3 must answer**: the wait has nothing to wait for and must not hang on it.
  - The remaining four (`RecordingScheduler`, `CapturingScheduler`, `InertScheduler`,
    `ManualScheduler`) are recording or inert doubles that no stop path drives.

This slice adds no SPI surface and no version bump, and it strictly improves `RestPlugin.stop()` —
though `RestPlugin` is a poor *fixture* for testing it, because `HttpClient.close()` waits for all
in-flight operations with no bound of its own, so a REST source with a slow request in flight can
routinely exceed 5s. That is an argument for the deadline being configurable, which it is.

### 4. A registering thread factory — not a bare `ThreadFactory`

> **Forward note (ADR-0038).** A thread handed out by this factory is a crossing ADR-0038's guarantee
> does not reach: its context class loader is whatever the factory's *creating* thread carried, and the
> library the thread belongs to will resolve classes by name against that. The slice that ships
> `threadFactory()` owes those threads the plugin's own loader — set it in the factory, where the plugin
> is known, rather than leaving it to the library.

`Scheduler` gains a way to obtain threads **the host retains**:

```java
/** Platform threads the host names, tracks, interrupts and joins under the stop deadline. */
default ThreadFactory threadFactory() { … }
```

An earlier draft proposed a bare `ThreadFactory` and claimed the threads would be "closed with its
scheduler". **They would not**: a factory hands out threads the host never sees again, and
`shutdownNow()` reaches only its own executors. What is specified here is a **registry** — the
scheduler keeps a weak reference to every thread it issues and, on close, interrupts and joins them
within whatever remains of §3's budget.

Two mechanics worth stating because they read as tricks and are actually the correctness argument. A
weak reference to a **live** thread never clears — a running thread is a GC root — so the registry
sees exactly the threads that still matter and nothing it would have to guess about; and it prunes
cleared refs, or a long-lived scheduler accumulates one entry per thread ever issued. The interrupt is
a **last resort after** `stop()` has already had its window, not a parallel drain: interrupting a
library-owned thread acts on state the host does not model, and a thread inside a channel operation
has that channel closed under it.

What it buys, stated exactly:

- for a library that starts its threads **from a supplied factory** (an agent runner, most
  socket clients), the host names them, can attribute them to a source, and gets a best-effort join;
- for threads a library creates **internally**, nothing. `HttpClient.newBuilder().executor(...)`
  accepts an executor and still runs its own selector thread — the repo's own counterexample, and the
  reason this is described as attribution plus a best-effort join rather than as drainability.

**Platform threads, not virtual.** A busy-spin idle strategy on a virtual thread monopolises a
carrier; two such agents can starve every virtual thread in the JVM, including the host's own. A
library that busy-spins must get platform threads or none.

### 5. The exception, with obligations — and one the first draft missed

A library that starts threads no factory can reach is permitted. The plugin then owes:

- acquire no earlier than `start`, release in `stop` — not in a finalizer or a JVM hook. (`RestPlugin`
  is the model: config in `init`, client in `start`, closed in `stop`, so the resource's lifetime
  matches the source's across supervisor restarts.)
- **cease delivery promptly and never resume**, per §1.2;
- **stay answerable after its resources are gone.** `health()`, `refuseScope()` and `scopeReleased()`
  may be called *during or after* `stop()`, and the TCK requires `refuseScope` to be total. A plugin
  that shuts its engine down and nulls the field then throws out of a post-stop call — and this is
  exactly the plugin class most likely to hold an un-null-checked handle. They answer
  "stopped"/empty/no-op; they do not throw.

**No `ownsThreads()` descriptor field.** An earlier draft proposed one. It has no consumer — nothing
would read it — and this repo's own rule is that a descriptor is a claim while the override is the
capability (`subscribeCapable`, `answersScopeRefusals`, `signalsRelease` are all derived from the
class). A boolean an author can forget is unfalsifiable, and `PluginDescriptor` is a record, so adding
one is a binary-breaking constructor change for every existing plugin jar. The observable that matters
— a plugin whose `stop()` overran — is produced by §3 and needs no declaration.

### 6. The TCK asserts what is checkable, which is what it already asserts

"No raw threads" is not portably checkable, which is presumably why it was described and never
written. `stopCancelsActiveSubscriptionsAndIsIdempotent` already drains to quiescence after `stop()`
and requires that deliveries do not resume — which is §1.2 exactly. That case becomes the threading
contract's test, and the outline's thread-factory claim is deleted rather than left as a promise
nothing keeps.

It must reach **every declared capability**, not just SUBSCRIBE: it is gated on
`assumeTrue(SUBSCRIBE)` today, and `RestPlugin` declares QUERY and COMMAND — so the repo's one
thread-owning plugin is the one the case skips. What each capability owes is the table in §1, which
this case asserts rather than restates.

**Two of the three rows are portably checkable and the third is not**, and §6 says which rather than
mandating coverage the kit cannot express:

| row | TCK case | why |
|---|---|---|
| SUBSCRIBE | asserted | drain to quiescence after `stop()`, then require no further delivery — the existing case. |
| QUERY | asserted | `querySpec()` already exists: obtain a cursor, call `stop()`, require `nextPage()` empty. |
| COMMAND | **obligation, no portable case** | `commandRequest()` gives a request, not an *in-flight* one, and there is no hook to hold a command open across `stop()`. Making one means a plugin-supplied gate the test releases after `stop()` — deferred, because a fixture that every plugin must implement to test one row is a worse trade than a stated obligation. |

**The QUERY row is not novel in this repo, only undocumented — and one bundled plugin does not yet
comply.** `SqlPlugin.java:115-116` already closes its tracked `openCursors` in `stop()`, which is the
model. `RestPlugin` does not: it closes the `HttpClient` and sets health down (`RestPlugin.java:90-95`)
but tracks no cursors, and `RestQueryCursor.java:35` gates `nextPage()` on a `cancelled` flag that only
`cancel()`/`close()` set — so a cursor handed out before `stop()` keeps yielding its buffered rows
afterwards. Since `RestPluginTckTest.java:74-76` overrides `querySpec()`, the new case runs against it
rather than skipping, and **lands red unless the tracking lands with it**. See Slicing.

## Alternatives considered

- **Keep the ban and refuse thread-owning libraries.** Honest, and it makes the framework unusable for
  FIX, Aeron, and most socket clients — while a bundled plugin already violates it. Rejected as
  fiction.
- **A bare `ThreadFactory`.** Rejected: it relabels the exception as compliance (§4).
- **`Scheduler.executor()`.** Unnecessary — `ctx.scheduler()::execute` already is one.
- **Run thread-owning sources out-of-process only.** Attractive, and the adapter tier is where that
  would live — but it is Kafka-only and #205 defers it, so this would refuse today's monolith the one
  deployment that works.
- **Leave the rule and fix only `stop()`.** Tempting, since §3 is the only part that is strictly an
  improvement. Rejected because the rule would still be asserted seven times, enforced nowhere, and
  contradicted by `RestPlugin`.

## Consequences

- A source may be built on a thread-owning library without lying about it.
- **Seven documents assert the struck rule and all move with this ADR**: `plugin-spi.md`'s threading
  contract and TCK outline, `Scheduler`'s javadoc, `adr-0009:33` (struck in place, with an "amended by
  ADR-0036" note per the decisions README), `06-backend-architecture.md:63`,
  `dynamic-loading.md:118`, R13's prevention column, and `adr-0035:3186`.
- **R13's prevention column loses a clause.** "Plugins never own raw threads" was listed as a
  *prevention* for classloader-retirement leaks; a library thread the host cannot reach pins a retired
  loader. Whether an owned-thread plugin is eligible for hot reload at all is a question for the slice
  that builds hot reload (Phase 2) — not decided here, because nothing reloads today. **Recorded in
  R13's own row**, since "recorded there" names no artifact otherwise.
- **ADR-0035 slice 9's close-path argument is amended in place.** It says `close()` need not signal
  `scopeReleased` *because* "every TASK a plugin runs dies with it… a reason that cannot be raced".
  For a plugin with its own threads that is no longer true; the amendment states that the argument now
  rests on §3's bounded stop plus the host's fence rather than on a global invariant.
- **ADR-0024's ban is narrower than the first draft said.** The enforcer bans two GA coordinates
  (`com.github.oshi:*`, `net.java.dev.jna:*`), not native code. A new native-bearing dependency owes
  its own entry or its own ADR; nothing catches it automatically.
- **A pre-existing doc drift is corrected in passing.** `plugin-spi.md` §Public interface documents
  `PluginContext` with `MeterRegistry metrics();` (line 110) and `void tableStatus(String, TableStatus);`
  (line 114). Neither exists: `PluginContext.java:12-13` names both as M4 work. Not this ADR's doing, but
  this ADR edits that file and §3's overrun counter turns on exactly that distinction — so the two lines
  are marked as not-yet-implemented in the slice that touches the file.
- **Versioning.** §4 adds `Scheduler.threadFactory()`, which a **plugin calls on a host object** — the
  same direction as `PluginContext.invalidate`, so a plugin using it while declaring an older SPI
  version loads and then throws `NoSuchMethodError`. `HostSpi.VERSION` takes the next minor with that
  slice (0.6.0 went to `PluginDescriptor.ANY_PARAM`, #318, so 0.7.0 unless another lands first), and `HostSpi`'s own note ("the first one that does is the one that owes a gate for it") is
  discharged there. §3 and §6 add no SPI surface and need no bump.

## Slicing

Checked by dependency direction rather than by subject, per CLAUDE.md:

1. **Docs + TCK (§1, §6), plus `RestPlugin`'s cursor tracking** — corrects seven documents and extends
   the existing quiescence case to every declared capability. It is *not* docs-only: §1's QUERY row is a
   **new** obligation, and `RestPlugin` does not meet it, so the extended case turns `RestPluginTckTest`
   red. The slice therefore includes tracking outstanding cursors in `RestPlugin.stop()` and cancelling
   them there, **modelled on `SqlPlugin.java:115-116`**, which is what makes the QUERY row a *documented*
   obligation rather than a newly imposed one. Shippable alone; leaves nothing worse.

   Stated plainly because an earlier draft of this section called the slice "no behaviour change" and it
   is not — the failure would have been loud and immediate, one build rather than a defect, but the cut
   would have claimed an independence nobody had checked, which is the failure CLAUDE.md names.
2. **The stop window (§3)** — host-only, no SPI surface, no version bump. Strictly improves
   `RestPlugin.stop()` today. Shippable alone; independent of 1.
3. **The registering factory and the obligations (§4, §5)** — after both. It needs §1.2's restatement
   to state its obligations against, and §3's deadline to have something to join within. Shipping §4
   earlier, with the drainability claim, would leave the system **worse**: an author would hand the
   factory to a library and believe the host drains it, which is a false guarantee where there is
   currently no guarantee at all.

The burden is on the cut and it is met for 1 and 2; 3 is genuinely dependent and is not cut further.

## Testing

Each fails when the property is removed:

1. **A plugin that resumes delivery after `stop()` FAILS** — §1.2, on every declared capability, so
   the QUERY/COMMAND path (the repo's only thread-owning plugin) is covered rather than skipped.
2. **`stop()` completes inside the deadline without interruption** — a plugin whose `stop()` blocks on
   a latch under the deadline finishes its shutdown; one that exceeds it is abandoned. Both halves,
   because a deadline that never fires and one that always fires look identical from the passing side.
   Driven by a latch and an injected deadline, not `Thread.sleep` (Checkstyle bans it in tests).
3. **Host shutdown is bounded by ONE deadline, not N** — asserted on elapsed time with several slow
   sources, because the serial version passes every per-source assertion.
4. **The singleton lease is released before the drain wait** — asserted on a standby acquiring while
   the outgoing member is still draining.
5. **A thread from `threadFactory()` is named, is a platform thread, and is joined on close** — and
   one the library started internally is **not**, asserted as a known limit rather than left to be
   discovered.
6. **A stopped plugin still answers** `health()`, `refuseScope()` and `scopeReleased()` without
   throwing.
7. **The accept direction**: an ordinary polled plugin is unaffected by all of it, which is what keeps
   this from being a change every existing source must react to.
8. **The overrun observable fires, and only on an overrun** — a plugin whose `stop()` exceeds the budget
   increments the counter and logs the `WARNING` naming the source; one that stops inside it does
   neither. Both directions, for the reason case 2 gives: §5 drops `ownsThreads()` on the strength of
   this observable, and a signal that always fires is as useless as one that never does.
