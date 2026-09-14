# ADR-0035 — Parameterised subscriptions and pull-based data sources

**Status**: Proposed
**Fixes**: #184 (a source must produce its whole table before anything narrows it, and must push to
stay fresh)
**Extends**: [ADR-0009](adr-0009-unified-datasource-plugin-spi.md) (the plugin SPI it widens),
[ADR-0033](adr-0033-view-parameters-and-record-views.md) (view parameters, whose shape this borrows one
layer down)
**Date**: 2026-09-14

## Context

Two assumptions are wired into the data plane, and both fail for a large class of real sources.

**A source can produce its whole table.** `SourceHandle.demand(Set<String> tableIds)` says a table is
wanted; it cannot say *which part*. `DataSourcePlugin.subscribe(TableSpec, SubscriptionListener)` takes
no predicate. The client's `filter` travels as far as the ViewInstance, which applies it **above** the
table — so materialisation is whole-table by construction, and a `filter` is a narrowing of something
already produced.

**A source pushes.** `subscribe` hands the plugin a listener and waits. A source that cannot observe
its own changes has no way to say "read me again", and nothing asks it to.

The motivating case is a filesystem view listing the working directory, which the user can navigate.
Enumerating every directory on the machine is not a slow correct answer; it is a wrong one. And the
source is not told when a directory changes, so what is on screen has to be re-read — on navigation, or
because someone asked.

### What already exists, and is not being reinvented

| | |
|---|---|
| `Subscribe.filter`, `SubscribeUpdate.filter` | the client can already express a scope and **re-point a live subscription with no teardown** — wired end to end by ADR-0033's view params (#180) |
| `snapshot(TableSpec, SnapshotRequest{filter, maxRows})` | push-down filtering **already exists**, on the one-shot path |
| `TABLE_STATUS: LIVE \| STALE \| ERROR` | a staleness signal already driving panel UX (doc 08) |
| `SubscriptionListener.onClear()` | a source can already invalidate wholesale |
| `Capability.SUBSCRIBE \| QUERY \| COMMAND` | declared per plugin, routed by the host, validated at publish |

So the client half is largely built. What is missing is below it.

### Constraints that decide most of the design

**The plugin SPI is a published contract.** Plugins ship as independently built, shaded jars behind a
version header (`SolisCode-SPI-Version`) and a child-first classloader. Any change here has to leave
every existing plugin compiling and behaving exactly as before.

**Demand is not a local ref-count.** It is a Kafka **compacted topic keyed `(uiServerId, tableId)`**,
with full-set semantics, tombstones on release, a liveness TTL, and a union the adapters materialise
(transport-spi.md). Scoping demand changes that key, that union, and the expiry story.

**The scope space can be unbounded.** A machine has effectively unlimited directories. Anything that
caches per scope must evict, and demand must genuinely release, or the filesystem source is a memory
leak with a navigation UI.

## Decision

### 1. Two channels, and one rule for telling them apart

A subscription carries **`params`** and a **`filter`**, and they are different in kind:

> **`params` say which data exists. `filter` narrows data that already does.**

| | `params` | `filter` |
| --- | --- | --- |
| what absence means | **nothing yet** — the subscription is UNSET and the source is never called | **everything** |
| who must honour it | the **source**, always | nobody must; it is a hint |
| what happens if ignored | there is no correct behaviour to fall back to | the view engine applies it anyway, correctly but slowly |
| may be **required** | yes, declared in table metadata | no |
| shape | named, typed values | a predicate over columns |

The rule an author or a plugin writer needs is the first line, and the test for it is the second row:
**if the source ignoring it would still be correct, it is a filter.** A filesystem's directory fails
that test — ignoring it means enumerating a machine — so it is a param. A SQL source's
`price > 100` passes it: ignoring it returns more rows than needed and the engine drops them.

Two channels rather than one is a deliberate cost. The alternative — folding scope into `filter` as
push-down — was rejected because push-down is necessarily **advisory** (the engine must re-apply it,
since a source may ignore it), and a source that *cannot* be correct without the value needs a channel
that is a contract. Calling both things "filter" would make "must" and "may" the same word.

```jsonc
{
  "id": "files",
  "type": "source",
  "source": "fs",
  "key": ["path"],
  "params": [{ "id": "dir", "type": "string", "required": true }],
  "columns": [ /* … */ ]
}
```

A table declaring a **required** param is never subscribed without one: publish rejects a view bound to
it that cannot supply one, and at runtime the subscription is UNSET until a value arrives — the same
state ADR-0033's record view already shows rather than displaying an arbitrary row.

### 2. The SPI change, and what an existing plugin sees

```java
/** What a subscription asks of a source. `params` are a contract; `filter` and `maxRows` are hints. */
public record SubscriptionRequest(Map<String, FieldValue> params,
                                  Optional<FilterExpr> filter,
                                  int maxRows) {}

public interface DataSourcePlugin {
    /** Existing signature — unchanged, and still the whole contract for a whole-table source. */
    default Subscription subscribe(TableSpec table, SubscriptionListener listener) { … }

    /** Widened: the default delegates, so every existing plugin keeps working untouched. */
    default Subscription subscribe(TableSpec table, SubscriptionRequest request,
                                   SubscriptionListener listener) {
        return subscribe(table, listener);   // ignores params: correct iff none are required
    }
}

public interface Subscription extends AutoCloseable {
    /** Re-point to new params without teardown. Default: closed and reopened by the host. */
    default void repoint(Map<String, FieldValue> params) { throw new UnsupportedOperationException(); }
    @Override void close();
}
```

**The default delegation is safe exactly where it is honest.** A plugin that has not been widened
ignores `params` — which is correct for a table that declares none, and wrong for one that declares
some. So the host **refuses to start a source** whose plugin has not widened `subscribe` if any of its
tables declare params, at reconcile, with the plugin named. That is the difference between a default
that preserves behaviour and one that silently drops a requirement.

`repoint` has a default that throws, and the host catches it: a plugin that cannot re-point gets
close-then-reopen, which is correct for any source and free for a stateless one. Only a plugin with an
expensive connection needs to implement it.

### 3. Scoped demand, and what that costs

Demand becomes keyed by **(table, scope)**, where a scope is the canonicalised param tuple — sorted by
param name, with values rendered in their declared type's canonical form, so that two sessions asking
for the same thing produce the same key and share one materialisation.

This is where the design stops being local. Demand today is a compacted Kafka topic keyed
`(uiServerId, tableId)`; scoped demand keys it `(uiServerId, tableId, scope)`. Three consequences,
named here rather than discovered in a slice:

- **The compacted topic's key changes shape.** Full-set semantics still hold per `(uiServerId,
  tableId)` — a UI server publishes the whole set of scopes it wants for a table — so a release is
  still a tombstone and the adapter still materialises a union. A scope is a topic-key segment, so it
  must be bounded in length; a param tuple that exceeds the bound is hashed, with the hash the key and
  the tuple in the payload.
- **The union an adapter observes is now a set of scopes**, not a boolean. An adapter that produces for
  a union of scopes must be able to produce for each; that is the same "honour params" requirement as
  §2, one layer out.
- **Eviction is mandatory, not an optimisation.** Directory scopes are unbounded. Demand must release
  on the last unsubscribe, and the TTL that already expires a dead UI server's demand now bounds the
  scope space too.

**A table with no params keeps today's key exactly** — the scope segment is empty, the topic layout is
unchanged, and nothing about an existing deployment moves. That is the only reason this is affordable.

### 4. Freshness: a pull source stays stateless

A source that cannot push implements **one method** and holds nothing:

```java
SnapshotResult snapshot(TableSpec table, SnapshotRequest request);   // already exists
```

No subscription, no listener, no timer, no diffing. The **framework** re-materialises and computes the
delta against what it already holds, so the client still receives ordinary record/patch/delete traffic
and cannot tell a pull source from a push one.

That placement is the decision. The alternative — the source polls internally and pushes diffs — means
every pull source re-implements polling, backoff, diffing and per-scope timers, and gets them subtly
different. The framework already holds the previous rows; it is the only party that can diff without
being told how.

**Four triggers, in increasing order of who asked:**

1. **A param change.** Navigating from `/home` to `/home/user` is a new scope, so it materialises
   because it is a different thing, not because anything went stale.
2. **An explicit refresh.** A framework action on the panel — the same mechanism as the framework
   actions ADR-0019 already defines, not a new frame — routed to a re-materialise of the scopes that
   panel holds.
3. **A declared cadence.** `refreshMs` on the table, for a source whose data drifts and whose cost is
   known. Absent means never: a table that only refreshes when asked is the default, because a cadence
   nobody chose is a poll nobody budgeted.
4. **A source-signalled invalidation** (optional, and the reason §1 matters): a source that *can*
   cheaply watch what is open may say so. It knows which scopes are open, because params told it.

```java
/** From the source, on the context it was given: "what you hold for this scope is stale." */
void invalidate(String tableId, Map<String, FieldValue> params);
```

The source sends **no data** — just the fact. A filesystem source watches only the directories
currently in view, which is a handful of watches rather than a filesystem crawl, and the framework does
the re-read. A source that implements none of this is still correct; it is simply only as fresh as its
triggers.

While a re-materialisation is in flight the table is `TABLE_STATUS: STALE`, which the panel already
renders — so "refreshing" is not a new client concept either.

### 5. Virtual tables: a scope must travel through

A virtual table over a scoped source is useless unless the scope reaches the source. So params
propagate **down** a pipeline the way demand already does (#45's transitive demand): a virtual table
declares which of its params map onto which input's params, and a pipeline whose input requires a param
that nothing supplies is a **reconcile** error, where the compiled schema already lives.

A virtual table that does not declare a mapping for a required input param cannot be materialised, and
saying so at reconcile is the difference between an unusable table and an empty one.

### 6. Validation

**At publish**, where the table's declared params are known: a param `id` is unique within its table
and is a known scalar type; a view bound to a table with a **required** param must supply it — from a
view param (ADR-0033), a link, or a literal default — and a view that cannot is rejected with the param
named. A `filter` referencing a param is a param, not a filter, and is rejected as a category error
rather than silently narrowing nothing.

**At reconcile**, where compiled schemas live: a virtual table's param mapping resolves, and every
required input param is supplied.

**At runtime**: a source whose plugin has not widened `subscribe` refuses to start if any of its tables
declare params (§2). A subscription missing a required param is UNSET, not empty — the client shows
"nothing selected yet", never "no rows", because those are different facts and a user can act on only
one of them.

## Consequences

**Positive.** A source can be asked for what is needed rather than everything, which is what makes a
filesystem, a large database table, or any naturally-scoped source viable at all. A pull-based source
becomes a single method with no lifecycle. The client half is already built, so most of this is below
the protocol.

**Negative.** Two channels reaching a source is a teaching burden, mitigated by §1's one-line rule and
its one-line test but not removed. Demand gains a dimension, and that dimension is in a distributed
compacted topic rather than a local map. A scope-keyed cache needs eviction, which is new operational
surface. And a pull source's freshness is now a property of its triggers rather than of the data, which
is a thing to explain in a panel rather than a thing that is simply true.

**Not addressed.** Paging *within* a scope — a directory with a million entries is still a whole
materialisation, and `Capability.QUERY` with its cursor is the existing answer for that shape. Nor
partial refresh: a re-materialisation reads a whole scope, and a scope is therefore the unit of both
demand and refresh, which is a deliberate simplification and the reason a scope should be small enough
to re-read.

## Implementation slices

1. **The SPI and the source half.** `SubscriptionRequest`, the widened `subscribe`, `Subscription.repoint`,
   the reconcile refusal for a plugin that has not widened, and the metadata `params` declaration with
   its publish validation. No transport change: demand stays binary, so a scoped table is demanded
   whole and the scope reaches the source through the subscription only. Demonstrable with an
   in-process source.
2. **Pull sources.** The framework-side re-materialise-and-diff, the three non-optional triggers (param
   change, explicit refresh, declared cadence), and `TABLE_STATUS: STALE` while in flight.
3. **Scoped demand.** The `(uiServerId, tableId, scope)` key, the union, release and eviction. Separated
   because it is the only part that touches the distributed layer, and because slices 1 and 2 are
   already useful in a single-process deployment.
4. **The filesystem source in demo-system**, and `invalidate`. The motivating case, last, where it
   exercises the whole path rather than shaping it.

## Testing

Each fails when the property is removed, rather than restating it:

1. A source declaring a required param is **never called without one** — asserted by a source that
   throws if its params are empty, which a whole-table subscription would trip immediately.
2. A plugin that has **not** widened `subscribe` refuses to start when its table declares params, and
   starts cleanly when it does not. The second half is the one that matters: it is what proves the
   default delegation still preserves every existing plugin.
3. Two sessions on the same scope produce **one** materialisation; on different scopes, two. Asserted by
   counting source calls, since sharing is a property no output reveals.
4. The last unsubscribe of a scope **releases** its demand — the leak this design would otherwise be.
5. A param change re-materialises; an unrelated param's change does not.
6. A pull source's rows reach the client as ordinary record/patch/delete traffic, so a client test
   cannot tell it from a push source.
7. A re-materialisation that returns identical rows produces **no** client traffic — the diff is real,
   not a re-send.
8. A subscription missing a required param is UNSET and **not** empty, asserted on the distinct states
   rather than on the row count, which is zero in both.
9. A virtual table whose input requires an unmapped param fails at **reconcile**, with the param named.
10. A `filter` referencing a param is rejected at publish as a category error — the case that keeps §1's
    distinction from eroding back into one channel.
