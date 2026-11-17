# ADR-0035 — Parameterised subscriptions and pull-based data sources

**Status**: Accepted (§2's `repoint` claim amended by [ADR-0039](adr-0039-repoint-is-not-host-driven.md); §2's and §6's per-param declarations given an exception for a config-driven plugin, `ANY_PARAM`, by #318, plugin-spi.md)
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
| `TABLE_STATUS: LIVE \| STALE \| ERROR` | a staleness signal **specified** in doc 08 as driving panel UX. This row said "already driving" until slice 4b went looking for the sender and found there wasn't one; the client half is still missing in the same way (nothing consumes it) and is 4c's. Kept in this table because the FRAME, its codec entry and its decoder are real and are not being reinvented — but it was a signal nobody sent to nobody, and reading this row as "working" is how it stayed that way |
| `SubscriptionListener.onClear()` | a source can already invalidate wholesale — and this row said only that until #241 asked what "wholesale" means once this ADR's own scopes exist. It is table-wide at every layer (the host's shared cache, the UI server's whole `MaterializedTable`, every subscriber of the table), and carries no scope anywhere, so one scope's source cannot use it without resetting all the others. Now refused on a scoped stream; still wholesale, and still used, on an unscoped one. The second row in this table to be read as fine and not be |
| `Capability.SUBSCRIBE \| QUERY \| COMMAND` | declared per plugin, routed by the host, validated at publish |

So the client half is largely built. What is missing is below it.

### Constraints that decide most of the design

**The plugin SPI is a published contract.** Plugins ship as independently built, shaded jars behind a
version header (`SolisCode-SPI-Version`) and a child-first classloader. Any change here has to leave
every existing plugin compiling and behaving exactly as before.

**Demand is not a local ref-count.** It is a Kafka **compacted topic keyed `(uiServerId)`** with the
whole demanded set in the value (this line said `(uiServerId, tableId)` until slice 6 was written
against the code; §3 below disproves it, and `KafkaTransport.publishDemand` has always keyed by
`uiServerId` alone),
with full-set semantics, tombstones on release, a liveness TTL, and a union the adapters materialise
(transport-spi.md). Scoping demand changes that key, that union, and the expiry story.

**The scope space can be unbounded.** A machine has effectively unlimited directories. Anything that
caches per scope must evict, and demand must genuinely release, or the filesystem source is a memory
leak with a navigation UI.

## Decision

### 1. Two channels, told apart by the question they answer

A subscription carries **`params`** and a **`filter`**, and they are different in kind:

> **`params` say which data exists. `filter` narrows data that already does.**

| | `params` | `filter` |
| --- | --- | --- |
| what it answers | **which data exists** | **which of it to show** |
| who must honour it | the **source**, always | nobody must; the view engine re-applies it |
| shape | named, typed values | a predicate over columns |
| may be obligatory | yes | **yes** — see below |

The test is about the QUESTION, not about the consequence: **would the source have to invent a value to
proceed?** A filesystem source handed no directory has nothing to enumerate *from* — there is no
"all files" it could fall back to that anyone wanted — so `dir` is a param. A SQL source handed no
`price > 100` has a perfectly good table to read; the predicate selects from it, so it is a filter.

**Obligatory is a separate axis from kind**, and an earlier draft got this wrong by putting
"may be required" only on params. Two things are obligatory for different reasons:

- A **required param**, because the source cannot produce anything without it. *Correctness.*
- A **required bound** — a filter the table insists on, declared as `requiresBound: ["ts"]`. A
  time-series source *could* correctly return ten years; being correct is not the problem. *Feasibility.*

Both make a subscription UNSET when unmet, and both are publish-checked. Keeping them on one axis
would have forced a time-series window to be modelled as a param, which it is not: `ts > X` genuinely
selects from a table that exists, and modelling it as a param would mean a source cannot be asked for
an unbounded read even where that is the right thing.

**A param with a default is not UNSET.** Absence means the default; only a *required* param with no
value and no default leaves the subscription UNSET. An earlier draft said absence always means
"nothing yet", which contradicted the existence of defaults.

Two channels rather than one is a deliberate cost. The alternative — folding scope into `filter` as
push-down — was rejected because push-down is necessarily **advisory** (the engine must re-apply it,
since a source may ignore it), and a source that *cannot* be correct without the value needs a channel
that is a contract. Calling both things "filter" would make "must" and "may" the same word.

```jsonc
{
  "id": "files",
  "type": "source",
  "source": "fs",
  "key": ["dir", "path"],
  "params": [{ "id": "dir", "type": "string", "required": true }],
  "columns": [ /* … */ ]
}
```

A table declaring a **required** param is never subscribed without one: publish rejects a view bound to
it that cannot supply one, and at runtime the subscription is UNSET until a value arrives — the same
state ADR-0033's record view already shows rather than displaying an arbitrary row.

### 2. The SPI change, and what an existing plugin sees

**Both entry points take params, or the pull path is unusable.** An earlier draft widened only
`subscribe` and then told a pull source to implement the existing
`snapshot(TableSpec, SnapshotRequest{filter, maxRows})` — which has no params, so the motivating source
could not receive `dir` through the very path §4 assigns it, and would have had to smuggle the
directory back through `filter`, which §1 exists to forbid. `SnapshotRequest` gains `params` too, and
the two requests carry the same three things for the same reasons.

Params are a **`FieldMap`** — already "the cross-SPI currency for record fields", already immutable and
typed, and already in the parent-pinned `webui-common` that every plugin shares. An earlier draft of
this section wrote `Map<String, FieldValue>`, which is not a type this project has; inventing a second
typed-scalar-map for params would have been a vocabulary nobody asked for.

```java
/** What a subscription asks of a source. `params` are a contract; `filter` and `maxRows` are hints. */
public record SubscriptionRequest(FieldMap params,
                                  Optional<FilterExpr> filter,
                                  int maxRows) {}

/** The same three, on the pull path. `params` is new; the other two already existed. */
public record SnapshotRequest(FieldMap params,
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
    /** Re-point to new params without teardown. The host NEVER calls this — amended by ADR-0039. */
    default void repoint(Map<String, FieldValue> params) { throw new UnsupportedOperationException(); }
    @Override void close();
}
```

**The default delegation is safe exactly where it is honest.** A plugin that has not been widened
ignores `params` — which is correct for a table that declares none, and wrong for one that declares
some. So the host **refuses to start a source** whose plugin has not widened `subscribe` if any of its
tables declare params, at reconcile, with the plugin named. That is the difference between a default
that preserves behaviour and one that silently drops a requirement.

**But that refusal is a compatibility guard, not a trust mechanism**, and the difference matters. It
catches a plugin nobody rebuilt. It does not catch a plugin that overrides the widened method and then
delegates to the old one, ignoring `params` while appearing to honour them — which is exactly what a
half-finished migration looks like. So the real contract is declared, not inferred:

- the plugin's **descriptor** names which of its tables' params it honours, the way it already declares
  capabilities, and the host checks the declaration against the metadata;
- a **TCK** — a small harness a plugin author runs — asserts the behaviour: given a required param, the
  rows come back scoped. Declaring is cheap to get wrong; the TCK is what makes it true.
  Since **#210** it does: `subscribedRowsBelongToTheScopeAskedFor` and
  `snapshotRowsBelongToTheScopeAskedFor` compare every delivered row against the scope asked for, using
  the host's own `ScopeValues.matches` rather than a second copy of the rule. Both are gated on a
  non-empty `scopeParams()`, so a non-empty value is what turns scope conformance on for a plugin.

**What a declaration never had to carry, because ingest does.** An earlier draft of this section said
such a lie was one "the host cannot catch". That was true when it was written and false by the end of
this same milestone: `SourceIngestBridge.outOfScope` compares every row against the scope its stream
was opened for and DROPS the ones that disagree, before the row reaches the table's shared cache. It
covers every path a plugin's rows take, structurally rather than by inspection — the four
`SubscriptionListener` methods funnel through one private `emit`, the pull driver (§4) feeds the same
bridge, and there is exactly one construction of a bridge in production (`SourceRuntime.Table.newBridge`).
The guard cannot be made vacuous by an empty scope either: that needs an unscoped demand on a
parameterised table, which `SourceRuntime.applyDemanded` refuses. Pinned by
`ScopedDemandTest.aRowFromAScopeTheStreamDidNotAskForIsRefused` and
`…bareDemandForAParameterisedTableIsNotFabricatedIntoAnEmptyScope`.

> **Amended (#318): a plugin may declare `ANY_PARAM`** (plugin-spi.md) when its params are named by its
> config, which the descriptor is read before. The host then cannot check the declaration, and the
> ingest guard below catches a disagreeing column only when the source supplied it: a plugin that fills
> a param column in itself (the REST plugin stamps its URL-path params) supplies the very value the
> guard compares. For such a column, the plugin's narrow stamping rule and its tests are what stand
> between a mistake and a relabelled row.

So the descriptor and the TCK are not what stands between a lying plugin and a leak; ingest is. What
they buy is **where the author finds out**. A dropped row is contained but silent to its author: the
symptom is a short panel and one WARNING per bridge, in production. The TCK turns that into a red test
in the plugin's own build, naming the contract — which is why it is worth having even though nothing
depends on it for safety.

The reflection check stays as the first line, because a plugin built against the old SPI cannot declare
anything and should fail early with a clear message rather than at the first subscription:

```java
Method m = plugin.getClass().getMethod("subscribe", TableSpec.class,
                                       SubscriptionRequest.class, SubscriptionListener.class);
boolean widened = !m.isDefault();          // verified: false for an un-overridden default, true otherwise
```

`Class.getMethod` resolves to the most specific implementation, so an un-overridden default reports
`isDefault() == true` and `getDeclaringClass() == DataSourcePlugin.class`, while any override — in the
plugin class or in an abstract base inside its own jar — reports the plugin's own class. The
child-first classloader does not interfere: the SPI package is parent-pinned, so there is exactly one
`DataSourcePlugin` to compare against.

~~`repoint` has a default that throws, and the host catches it: a plugin that cannot re-point gets
close-then-reopen, which is correct for any source and free for a stateless one. Only a plugin with an
expensive connection needs to implement it.~~

> **Struck — amended by [ADR-0039](adr-0039-repoint-is-not-host-driven.md)** (#222). The host never
> called it, and cannot: it reconciles a *set* of scopes, so a scope change at the plugin boundary
> already IS close-then-reopen, and there is no "same subscription, re-pointed" to hand a plugin — the
> reason this ADR's own slice list gives for per-scope demand. `repoint` stays on the SPI, deprecated,
> because removing published SPI surface is a major bump plus a dual-support cycle. A plugin with an
> expensive connection has no way to avoid the reopen today; implementing `repoint` does not give it
> one. Mind the two tiers: §4's `repoint` and the slice list's "told to the client so it drops selection
> and scroll" are the CLIENT's `PanelStore.repoint()`, which is live and correct; slice 1's
> `Subscription.repoint` in that same list is this SPI method, and is what ADR-0039 amends.

### 3. Scoped demand, and what that costs

A **scope** is the canonicalised param tuple — sorted by param name, values in their declared type's
canonical form — so two sessions asking for the same thing produce the same scope.

**The topic key does not change. The scope set goes in the VALUE.**

```
key    (uiServerId)                   ← unchanged from today
value  { <tableId>: { scopes: [ … ] } }   ← was a bare table-id set
```

An earlier draft of this block wrote the key as `(uiServerId, tableId)`, following
`transport-spi.md`, and both were wrong about the code: `KafkaTransport.publishDemand` keys the
compacted topic by **`uiServerId` alone** and puts the whole table set in the value. That makes the
set-in-value model *more* continuous with what exists than the table claimed, not less — but the
claim "an existing deployment's bytes do not move" was being asserted against a key shape nothing
uses, so it is corrected here and `transport-spi.md` is corrected with it.

An earlier draft said both — that the key gained a scope segment *and* that full-set semantics still
held per `(uiServerId, tableId)`. Those are different models and it cannot be both: with scope in the
key, compaction gives latest-per-scope membership and a release is a per-scope tombstone; with the set
in the value, there are no per-scope tombstones and a release is a smaller set. Naming the wrong one
would have been found in slice 6, in Kafka, at the worst possible altitude.

**The set-in-value model is chosen because it preserves every existing invariant exactly:**

| | today | with scopes |
| --- | --- | --- |
| key cardinality | one per SERVER (this cell read "one per (server, table)" until slice 6 was written against the code — the same leftover as the row below) | **the same** — bounded, not unbounded |
| full-set semantics | the whole demanded table set | the whole demanded **scope** set, per table |
| release | tombstone the key | publish the smaller set; tombstone when empty |
| liveness TTL | expires a dead server's demand | **unchanged in kind, per SERVER** — which is what the key is; this row said "per (server, table)" until slice 6, a leftover from the key model the paragraph above rejects |
| a table with no params | one key, presence | one key, one empty scope — **encoded as today's presence marker**, explicitly, so an existing deployment's bytes do not move |

The cost is that every scope change republishes the whole set for that table, and the value grows with
**concurrently demanded** scopes — bounded by live subscriptions, not by navigation history. That is
the right thing to bound by. (**Slice 3b-ii would change this** and is PARKED: a release
grace makes the bound live subscriptions plus at most N recently released scopes. Recorded here so
that whoever resumes it knows the sentence it has to amend, and so that nobody reads this bound as
still holding once it does.) Key-per-scope would have accumulated a key for every directory ever
visited, and compaction only reclaims a tombstoned key after its retention.

**The union an adapter observes becomes a set of scopes**, not a boolean; an adapter producing for a
union must be able to produce for each, which is §2's "honour params" one layer out.

#### Records carry no scope, so the KEY must carry it

Demand is scoped; the record stream is not. Rows flow on `swp.records.<tableId>`, partitioned by
murmur2 on `RecordKey`, with no scope in the key, the value or the headers. So an adapter producing
two scopes of one table puts both on one topic, and a consumer cannot tell them apart: `/home`'s files
and `/etc`'s merge, and tenant B's `orderId=7` arrives as an update to tenant A's.

The fix is not to tag records. It is to recognise what the collision means:

> **A scoped table's key must be unique across its scopes.** If two scopes can produce the same key
> with different data, they were never two scopes of one table — they were two tables.

That reads as a constraint and is really a definition. A table is a keyed set of rows; a key that
means different things depending on how you asked is not a key.

It is tempting to say the motivating case satisfies this without trying, because a file's path is
globally unique and already *contains* its directory — an earlier draft said exactly that, and it is
the kind of true statement that produces a table which will not publish. Uniqueness is not the rule.
The rule §7 enforces is that a param's column is a **key** column, because a consumer derives a row's
scope from its param COLUMNS and cannot parse one out of a key it did not choose the shape of. So the
key is `(dir, path)`: the `path` half carries the uniqueness, the `dir` half carries the attribution.
A tenanted table does not satisfy the rule with `orderId` alone either — and the honest reading there
is the same, that `orderId` was never its key; `(tenantId, orderId)` is.

**But unique keys stop rows MERGING, not rows ARRIVING.** Two UI servers demanding different scopes of
one table both consume `swp.records.<tableId>`, so a server that demanded `/home` receives `/etc`'s
rows as well. Nothing collides — the keys differ — and the server still has no way to know that
`/etc/passwd` is not its business. Identity and routing are two problems and the invariant above only
solves the first.

So a scoped table carries **both** properties, and they are separately checked:

| | requirement | why | checked |
| --- | --- | --- | --- |
| **identity** | the key is unique across scopes | so two scopes' rows do not merge | a param that is a column must be a **key** column |
| **routing** | every param is **a column of the table** | so a consumer can tell which scope a row belongs to | publish: each param names a column |

With both, routing needs no transport change and no header: a row's scope **is** its param columns'
values, so a consumer keeps the rows whose param columns match a scope it demanded and drops the rest.
For the filesystem that means the table carries a `dir` column beside its `path` key — which it would
anyway — and for a tenanted table it means `tenantId` is a column *and* part of the key.

The alternative was a scope header on every record, with the UI server routing by it. That costs a
field on the hottest path in the system to buy what a declared column gives for free, and a header is
not queryable, sortable or visible to a filter.

**What this does not buy, stated so nobody assumes it:** scoping bounds what a **source produces**, not
what a **UI server receives**. A server consuming a table's topic sees every demanded scope's rows,
including scopes only another server asked for, and discards what it did not demand. That is
bandwidth, not a correctness or an entitlement boundary — and it is no worse than today, where a
demanded table arrives whole. A deployment needing rows for one tenant never to reach another tenant's
UI server needs topic-per-scope or separate deployments, and neither is in this ADR.

**Limits are part of the design, not an operational afterthought.** An unbounded scope space is only
survivable with numbers attached: a maximum scope count per (session, table) and per UI server, a
maximum canonicalised param byte length, a maximum materialised row count per scope (C3's existing
accounting, now per scope), and — because the whole set is one Kafka message — a maximum **serialized
demand value size**, which the first three bound but do not cap. Exceeding any of them is a
`SUBSCRIBE_REJECT`, not a silent truncation: a demand message that will not publish must fail where a
user can be told, not on a broker. (**Slice 3b-ii, when it lands**, inherits a decided rule: once a
payload limit exists the publish path trims release graces earliest-deadline-first until the payload
fits, and only then may a subscribe be refused — speculation yields before a user does. Note for
whoever builds those limits: only the per-session count is built today, and a graced scope can never
occupy a slot under it, because it belongs to no session and is post-translation.) The
liveness TTL is **not** an eviction policy for scopes — it expires a dead server's demand, which is a
different problem — so eviction is explicit: demand releases on last unsubscribe, and a materialisation
with no demand is dropped. (**Slice 3b-ii would defer** a release caused by a NAVIGATION by a
configured grace, while a session end and an entitlement revocation still release at once. Parked;
this sentence holds today.)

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

**The diff needs a contract, or it invents deletions.** Four rules, each closing a way the naive
version is wrong:

- **A truncated snapshot never generates deletes.** `SnapshotResponse.truncated` already exists, and a
  snapshot cut at `maxRows` says nothing about the rows beyond the cut — treating their absence as a
  deletion would delete most of a large scope on every refresh. A truncated refresh updates and inserts
  only, and the table is flagged as incomplete.

  **"Flagged" has no client-visible path yet**, and saying so is the point: `TableStatus` is
  `LIVE | STALE | ERROR` and none of them means "complete but cut". The adapter-side behaviour — no
  deletes — is the half that matters for correctness and lands with the driver; the visible half is a
  subscription DATA STATE rather than a health value, and lands with the slice that introduces one.
- **A key change is a delete plus an insert**, never a patch. Identity is the key; a row whose key
  changed is a different row.

  **Bounded by what the plugin's key expresses.** A `RecordKey` is an opaque string the plugin chose,
  so the framework sees a key change only when the plugin returns a different key. A source that keeps
  one key while the entity behind it changes — a recycled thread id under a stable `(pid, tid)`, say —
  produces no key change to detect, and the right answer there is a full-row REPLACE rather than a
  patch, which an upsert already is. The rule therefore constrains the diff, not the source: it says
  what the framework does when it sees a new key, and it cannot say what a source failed to tell it.
- **A refresh carries a per-scope generation**, and a result from an older generation is discarded. Two
  refreshes can overlap when a source is slow — a navigation on top of a cadence tick — and the later
  answer must not lose to the earlier one arriving second.
- **Ordering is only required when truncating.** A source that returns a whole scope may return it in
  any order, because the diff is by key; one that truncates must be stably ordered, or `maxRows`
  selects a different arbitrary subset each time and the diff churns.

**Five triggers, in increasing order of who asked (the fifth added by #316):**

1. **A param change.** Navigating from `/home` to `/home/user` is a new scope, so it materialises
   because it is a different thing, not because anything went stale.

   **A re-point CLEARS; it does not diff.** The diff rules below are within one scope. Diffing across
   a re-point would emit a delete for every row of the old directory and an insert for every row of the
   new one, which is the right screen reached by the wrong story — and on a subscription the client
   must be told "this is now a different thing" so it can drop its selection, its scroll position and
   its pending edits. ADR-0033's record view already learned this: an empty delta clears nothing, and
   `repoint()` is the atomic re-scope.
2. **An explicit refresh.** A framework action on the VIEW — the same mechanism as the framework
   actions ADR-0019 already defines — routed to a re-materialise of the scope that view holds.

   **This line said "not a new frame", and slice 4d reverses that.** The action is the affordance;
   what it triggers is a SUBSCRIPTION verb, and a subscription verb is a frame — `VIEWPORT`,
   `SUBSCRIBE_UPDATE` and `LOCATE` are the same shape, each reached from a different piece of UI. The
   sentence was defending against inventing a second action-dispatch mechanism, which is still the
   rule; it overreached into the wire. It also said "the scopes that PANEL holds", which 4c's
   targeting settles differently: a panel can hold two views on two tables.
3. **A declared cadence.** `refreshMs` on the table, for a source whose data drifts and whose cost is
   known. Absent means never: a table that only refreshes when asked is the default, because a cadence
   nobody chose is a poll nobody budgeted.
4. **A source-signalled invalidation** (optional, and the reason §1 matters): a source that *can*
   cheaply watch what is open may say so. It learns a scope has OPENED because params told it — and
   slice 9 is where it learns one has CLOSED, which nothing told it until then.

```java
/** From the source, on the context it was given: "what you hold for this scope is stale." */
void invalidate(String tableId, FieldMap params);
```

`FieldMap`, not `Map<String, FieldValue>`: the latter was this section's first sketch and names a
PROTOCOL type the SPI does not use. A plugin already receives its scope as a `FieldMap` in
`SnapshotRequest.params`, so it hands back what it was given rather than converting it — which also
makes the scope compare equal, since `FieldMap` equality is by value *and value type*.

The source sends **no data** — just the fact. A filesystem source watches only the directories
currently in view, which is a handful of watches rather than a filesystem crawl, and the framework does
the re-read. A source that implements none of this is still correct; it is simply only as fresh as its
triggers.

5. **A command's declared `refreshes`** (#316, metadata 1.29). Trigger 4 is routed by the calling
   source's own id, so an action plugin cannot use it for a table a data-source plugin serves, and the
   framework splits those two kinds of plugin by design. A command names the tables a successful result
   makes stale, and the host that ran it re-reads every scope it holds for them through trigger 4's own
   debounced path. The relationship lives in the document that wired the two plugins together, not in
   either plugin (doc 07 §A command's `refreshes`).

**A refresh in flight is not `STALE`.** `TABLE_STATUS: LIVE | STALE | ERROR` already means something —
degraded freshness from source health, lag or failure — and an ordinary reload is not a degradation.
Overloading it would make a panel that is working perfectly indistinguishable from one whose source is
failing, which is the one distinction that status exists to draw. A refresh that *fails* is where
`STALE` is correct: the data on screen is now of unknown age, which is exactly what it has always
meant.

**But `REFRESHING` is NOT a `TableHealth` value, and an earlier draft of this section said it was.**
The draft asserted it as one and then, two paragraphs later, admitted that status is TABLE-shaped
while a refresh is per SCOPE — which is the argument against its own proposal. Source health belongs
to a table: the source is up, lagging or failing, and every subscription to it shares that fact. A
refresh belongs to a SUBSCRIPTION: two panels on two directories refresh independently, and telling
both that "the table" is refreshing is telling one of them something false.

So they are two signals with two shapes. `TableHealth` stays `LIVE | STALE | ERROR` and keeps meaning
source health. A subscription carries its own **data state** — refreshing, and incomplete — which is
about the rows this subscription holds rather than about the source behind them. Making the adapter's
status scoped instead was considered and rejected: over Kafka it means status records keyed by
`(table, params)` and two events per refresh per open scope, which is real churn for a signal the UI
server can address correctly on its own.

**`incomplete` is persistent where `refreshing` is transient.** A truncated materialisation is not a
moment, it is a property of what the subscription now holds: it stays true until a later untruncated
one clears it. Encoding it as `STALE` would say the source is degraded when it is working exactly as
asked.

**`REFRESHING` cannot be half-landed.** The client maps an unrecognised `TableHealth` to `LIVE`, so
adding the enum value without the client that reads it is worse than sending nothing: a refreshing
table would report itself healthy through a field specifically added to say it is not. The enum, the
client, and whatever surfaces it therefore land together — which is why they are one slice and not a
protocol change with a follow-up.

**And status is TABLE-shaped while a refresh is per SCOPE.** Two panels on two directories share one
table's status, so "refreshing" cannot be attributed to the one that is actually reloading without a
scope-addressed signal. That is a real design question rather than a detail, and it belongs with the
slice that makes the state visible.

### 5. Virtual tables: a scope must travel through

A virtual table over a scoped source is useless unless the scope reaches the source. So params
propagate **down** a pipeline the way demand already does (#45's transitive demand): a virtual table
declares which of its params map onto which input's params, and a pipeline whose input requires a param
that nothing supplies is a **reconcile** error, where the compiled schema already lives.

The mapping is **per input**, because the interesting pipelines have more than one:

```jsonc
{ "id": "files-with-owners", "type": "virtual",
  "params": [{ "id": "dir", "type": "string", "required": true }],
  "pipeline": [
    { "op": "join", "input": "files", "right": "owners",
      "paramMap": { "files": { "dir": { "ref": "dir" } }, "owners": {} } } ]
}
```

A map's values are **typed** — `{"ref": "<this table's param>"}` or `{"literal": <scalar>}` — and
a bare `"$dir"` is refused rather than guessed at: literals are permitted, so a string beginning
with `$` is both a plausible reference and a plausible value, and being wrong about which is silent.

- A **join** maps each side independently. A side needing no params gets an empty map; a side needing
  one that nothing supplies fails reconcile, naming the input and the param. The two sides need not
  agree on names, which is why this is a map and not an inheritance.
- An **aggregate** collapses rows but **not** scope: its output is still scoped by whatever its input
  required, because a `last(by: sampleTime)` over one directory is a different table from the same
  aggregate over another. An aggregate cannot *introduce* a scope, and cannot drop one.

  Which means **an aggregate must carry its scope into its own key**, and reconcile checks it: a
  `count` over a scoped input, grouped by nothing, produces one row with a constant key in every
  scope — and those rows collide exactly the way §3's invariant forbids, even though the input table
  was safe. The rule is that a scoped aggregate's `groupBy` must include the input's param columns,
  and a pipeline that does not is a reconcile error naming the param. This is the one place the key
  invariant can be broken by a table that never declared a param itself.

  This rule is checked AT THE AGGREGATE, and the tempting shortcut is wrong: "an aggregate's output
  schema is its `groupBy` plus its aggregates, so dropping a param column drops it from the output,
  and the rule one level up already refuses that". The output schema is a set of column NAMES, and a
  name can be dropped and re-created — an aggregate grouped by `name`, then a `derive` that builds a
  new `dir` out of `name`, then a second aggregate keyed on that, and the declared column is present
  and keyed while the rows behind it were folded two stages earlier. **A carrier that is computed
  once and read at the end is a name, not a binding.** So the scope is tracked through every
  stage, and each stage that would break the binding is refused where it happens: an `aggregate`
  that does not group by a carrier column, a `derive` that writes one (a derived column is an
  expression, not the scope the source was asked for), and a `project` that narrows one out.

  The project case is the one that looks like an exception and is not. Merely forgetting the claim
  there also forgets every rule that READS it — the aggregate rule and the join rule go quiet for
  the rest of the pipeline — so a single `project` turned a document refused with four errors into
  an accepted one, whose later join re-seeded the carrier from a second scoped input and made the
  final check agree. **A scope's column survives every stage**, which is what this section said
  before it was implemented as anything weaker. (A join's `select` writes columns too, but one
  colliding with a live carrier is already refused by the pipeline factory, so a select can only
  introduce a NEW name — and with the project refused, nothing frees an old one.) A
  **literal-pinned** input is the exception and is safe for the reason the rule exists:
  every row the stage sees is from one scope, so no two scopes can merge in a group.
- No operator may **enumerate** scopes. There is no "aggregate over every directory", because there is
  no way to ask a source what scopes exist — that would be the whole-table materialisation this ADR
  exists to avoid, wearing a pipeline.

### 6. A param is user input reaching a plugin, which is a new trust boundary

This is the part with teeth, and it does not exist today. A role either entitles a table or it does
not; every session that can see `processes` sees the same `processes`. A param breaks that: the table
is the same and the **data varies by a value the user supplies**. On the motivating source, that value
is a path.

So `params: { dir: "/etc" }` — or `"../../"` — is a request to read somewhere, arriving from a browser,
routed to a plugin, phrased as metadata. Nothing in ADR-0009's model was built to carry that.

**First, the fact that makes the rest tractable: a source is caller-blind.** There is no principal,
session or role anywhere in the datasource SPI — a plugin cannot know who is asking, by construction.
So a scope-keyed materialisation shared between two sessions cannot leak *through the source*: given
the same params it produces the same rows for everyone, and sharing is safe.

**Which means the risk is not sharing. It is that a param can WIDEN an entitlement.** Roles gate
tables; if `tenant_id` is a param the client supplies, a user types another tenant's id and the source
— caller-blind, doing exactly as asked — returns it. An earlier draft said "params narrow within an
entitlement; they never widen one", which was an assertion, not a mechanism.

**So a param declares where its value may come from**, and that is the mechanism:

| provenance | supplied by | for |
| --- | --- | --- |
| `client` | the view, a link, or a user control | navigation — a directory, a selected pid |
| `literal` | the table declaration — its `value` member, metadataVersion 1.21 (#187) | a fixed scope |
| **`principal`** | the **session**, never the client | `tenant_id`, `desk`, `region` — anything entitlement-bearing |

**The `literal` row was an assertion until #187.** No `value` member was parsed anywhere, so the
declaration carried nothing to supply, and the only reachable outcomes were the client supplying the
value — accepted exactly like a `client` param's, because `clientSuppliable()` excluded `principal`
alone — or nothing supplying it and the table being read unscoped. A provenance table is a trust
boundary, and a row of it that nothing implements is a constraint the document states and the server
does not enforce. From 1.21 a `literal` **must** declare a `value`, only a `literal` may, publish
validates it against the param's type and its own `values`/`pattern`, and the resolver injects it
beside the `principal` one. The refusal of a client-supplied value is deliberately **not** fenced: the
member is, but fencing the refusal would preserve the violation for every older document indefinitely.

**A view may not scope either one's column**, refused at publish from 1.21 (#187 MR review). Nothing
checked that, so a document naming a `literal` or `principal` param's column in a view param published
cleanly and then failed every scoped subscribe — the client does not see provenance, sends the value as
a source param, and the resolver rejects it. Publish demanding what runtime forbids is worse than
either rule alone, and this paragraph already says which way it goes.

A `principal` param names a claim on the session, and a client-supplied value for it is **rejected, not
overridden** — a document or a frame that tries is out of contract, and silently preferring the session
value would hide a client that believes it is choosing. Nor may one be supplied by a **link** or a
**literal default**: both are client-side or author-side values wearing a different hat, and both are
publish errors rather than runtime ones, because the document says statically that they are wrong.

**And the source declares which of its params are entitlement-bearing**, which turns the one mistake
this design otherwise could not catch into a publish error:

```java
// in PluginDescriptor, beside the capabilities it already declares
Set<String> entitlementParams;   // e.g. {"tenantId"} — values that decide WHOSE data this is
```

The plugin author knows. They wrote the `WHERE tenant_id = ?`. An app author declaring such a param as
`client` is then refused at publish, naming the plugin and the param, rather than shipping a table
where a user can type another tenant's id. An earlier draft called this "a smell the ADR cannot detect
and the reviewer must", which was giving up one step too early: the framework cannot detect that a
value is entitlement-bearing, but the source can *say so*, and saying so is cheap.

**The invariant this leaves, stated plainly:** every value a `client` param may take must be safe for
**every** role entitled to the table. If it is not, the dimension belongs in `principal`, in a
`literal`, or in the source's own configuration — and a source that knows this declares it.

> **Amended (#318):** an `ANY_PARAM` plugin names no params, so the host's refusal never fires for it.
> The REST plugin takes the declaration in its config instead (`table.<id>.principalParams`) and
> refuses on every read; with no such list, the invariant above is the operator's to keep.

**What this does NOT solve, so nobody assumes it does:** row-level entitlement. A `positions` table
whose rows carry a `desk` each user may or may not see is not a scoping problem and this ADR does not
address it; scopes are chosen by the asker, and a row-level policy is applied regardless of what was
asked. That is a separate mechanism and it does not exist today either.

**And the boundary that follows from §3 (#197):** a `principal` param scopes a table on a **KEY**
column — `TableParams` refuses one whose column is not in the key, because two scopes whose rows are
not distinguishable by key collide. So `desk` as a principal param means "this table is keyed by desk
and this session gets its own", not "filter a desk column on a shared table". The second reading is
the row-level mechanism above, which still does not exist.

**No bundled app declares one, and that is a gap with a cause (#197, and the root of #189).** Four
rules, each right on its own, together leave nowhere in the shipped configuration to put a
principal-scoped table:

1. a SOURCE table may only declare params its plugin names in `supportedParams` (§2), or any for an
   `ANY_PARAM` plugin (#318);
2. no bundled source has an entitlement-bearing param to name — the simulator reads no scope at all,
   and the filesystem plugin's only param is explicitly declared not entitlement-bearing (*"`dir`
   selects which directory, not whose data; what a session may see is the root's job"*);
3. a param's column must be a key column (above), and no bundled table has a claim-shaped key;
4. a VIRTUAL table's param must be carried through its pipeline to an input param, so that a scope
   becomes DEMAND — a derived constant column "demands nothing and only filters a column"
   (`VirtualScopeChecks`), so a virtual table cannot manufacture the key column either.

Each was verified by trying it: the two-stage `derive` + `aggregate` pipeline that re-keys on a
derived `desk` publishes past rules 1 and 3 and is refused by rule 4. So an exerciser needs a source
that declares an entitlement-bearing param — not a document change — and `webui.session.dev-claims`
exists ready to serve it. Until then the capability is covered by unit and resolver-level tests and
by nothing above them, which is recorded rather than implied.

This composes with §3 rather than complicating it: a principal-derived value is part of the
canonicalised scope, so two tenants produce two scopes and therefore two materialisations **naturally**,
with no role-aware cache key and no cross-tenant sharing to reason about. The entitlement is *in* the
scope.

It also gives the honest answer to "what if a role changes mid-session": the session's claims change,
so the scope changes, so it is a re-point — the same path as navigating. Nothing needs invalidating,
because the old scope was never this session's to begin with.

> **Amended (#197): that is right for a `client` param and wrong for an INJECTED one.** A re-point is
> something the CLIENT does, and it can only re-point to a scope it knows. For a `principal` param the
> server holds the value, so the client has never seen the old scope or the new one and has nothing to
> re-point *to*: left alone, the subscription keeps streaming the scope it was admitted under — the
> previous desk's rows — which is fail-open and strictly worse than the state before #197, where such a
> param could not be declared at all.
>
> So a claim whose value MOVES, or is withdrawn, drops the subscriptions it scoped, with
> `SUBSCRIBE_REJECT{STALE}`. `STALE` and not `UNAUTHORIZED` because the session may still READ the
> table — doc 09 §88-103's structural shape — and because `stale` is the only code for which a client
> re-subscribes rather than rendering terminal error text. A WITHDRAWN claim is STALE too: the session
> is not being denied the table, it can no longer satisfy a scope the declaration requires, and the
> re-subscribe then refuses with the accurate param-and-claim message. Calling it a denial would write
> a `subscription.revoked` audit event for a role change that never happened.
>
> The drop is a pass of its own, not a result of the authorization sweep, and the sweep's denials are
> subtracted from it — one token can move roles and claims together, and a client makes the FIRST
> terminal reject terminal, so emitting both would make the outcome depend on emission order.

**Beyond that, the framework cannot validate a param's meaning, and must not pretend to.** It does not
know that `dir` is a path, that paths have a root, or that `..` traverses. Only the source knows its
own domain. What the framework owes is to make that responsibility **explicit and un-skippable**:

- **The SPI states it.** A param reaching `subscribe` or `snapshot` is **untrusted input**, documented
  as such on `SubscriptionRequest`, in the same register as the redaction rule demo-system already
  carries. A source that resolves a param against a filesystem, a URL, a table name or a query
  fragment is responsible for confining it, and the SPI says so where an implementer will read it.
- **Metadata constrains what it can — but publish constrains the DECLARATION, and the server
  validates the VALUE.** A param declares its type, and may declare `values` (an enumeration) or a
  `pattern`. Publish checks that those constraints are well-formed; it cannot check a value, because
  the only values a `client` param ever has are typed by a user long after publish. An earlier draft
  said "publish enforces it and the source never sees anything else", which is the kind of sentence
  that leaves a runtime check unwritten because a publish-time one sounds like it already happened.
  The constraint is enforced where the value arrives — at SUBSCRIBE — and a value outside it is a
  rejection. That covers a "region" or an "environment" param completely; it does not cover a
  filesystem path, and the ADR does not claim it does.
- **The source is configured with its own bound.** The filesystem source takes a **root** in its data
  source's `config` — static configuration an operator sets, not a value a session supplies — and
  resolves every `dir` beneath it, rejecting anything that escapes after normalisation. The bound is
  the operator's; the navigation within it is the user's. (An earlier draft said `sourceOptions`, the
  per-table map. **Its three stated reasons stopped being true with #217** — the metadata schema has the
  field at 1.18, the reconciler populates it, and it resolves `${ENV}`. The conclusion survives on the
  reason that always mattered: a confinement root is per-**source**, one root an operator sets for the
  source, not one per table. It stays in `config` regardless.)
- **Roles still gate the table.** A session that cannot subscribe to `files` cannot reach the source at
  all, whatever it puts in `dir`. That remains necessary and — per the provenance rule above — is no
  longer assumed to be sufficient.

**A rejected param is a rejected subscription**, not an empty table: `SUBSCRIBE_REJECT` with a reason,
because "you may not read that" and "that directory is empty" are different facts and a user can act on
only one of them. The same goes for a param that is merely *wrong* — a directory that does not exist is
a rejection too, for the same reason.

This section is why slice 7 builds the filesystem source last. It is the first source whose params are
a path, and it is the one that proves the boundary rather than assuming it.

### 7. Validation

**At publish**, where the table's declared params are known: a param `id` is unique within its table
and is a known scalar type; a view bound to a table with a **required** param must supply it — a
`client` param from a view param (ADR-0033), a link or a literal default, a `principal` param from the
session and **from nothing else**, so a link rule or a default targeting one is a publish error — and a
view that cannot supply a required param is rejected with the param named, and a table declaring a
**required bound** (`requiresBound`) is rejected unless the bound names a real column and every view
bound to it can supply a predicate over that column — the same rule as a required param, on the other
axis of §1.

**Both halves of §3's scoped-table contract are checked here, because they are different rules:**
every param must **be a column** of its table (routing — a consumer derives a row's scope from its
param columns), and a param that is a column must be a **key** column (identity — two scopes' rows
must not merge). An earlier draft of this paragraph carried only the second, which would have let a
table publish that no consumer could route.

A `filter` referencing a param is a param, not a filter, and is rejected as a category error rather
than silently narrowing nothing.

**At reconcile**, where compiled schemas live: a virtual table's param mapping resolves per input
(§5), and every required input param is supplied. A scoped **aggregate**'s `groupBy` must include its
input's param columns, or its rows collide across scopes — the one way a table that declares no params
of its own can still break §3's key invariant, and therefore the one rule here that is not simply a
restatement of a publish-time check.

**At publish, on provenance and limits** (§6, §3): a `principal` param names a claim the session model
defines; a declared `values` or `pattern` is well-formed, and a `pattern` is bounded in length and
checked against catastrophic backtracking the way this project already checks its own regexes.

**At reconcile** (not at runtime — §2 and the slice list both say reconcile, and an earlier draft of
this line said runtime): a source whose plugin has not widened `subscribe`, or whose descriptor does
not declare the params its tables use, refuses to start, naming the plugin. **A param the plugin
declares `entitlementParams` must be `principal`, and that rule lives here too** — an earlier draft of
this ADR listed it under *publish*, which cannot work: publish validates a document on its own and has
no plugin registry to ask, so `entitlementParams` is not a fact it can see. Every rule that joins the
document to a descriptor is a reconcile rule, and refusing the *declaration* still means the widening
never exists at runtime.

**At runtime**: A client-supplied value for a `principal` param is a `SUBSCRIBE_REJECT`. Exceeding
a scope, param-size or row limit is a `SUBSCRIBE_REJECT` — never a silent truncation. A subscription
missing a required param or bound is UNSET, not empty: the client shows "nothing selected yet", never
"no rows", because those are different facts and a user can act on only one of them.

`SUBSCRIBE_REJECT` already exists with a reason code (doc 08), so the transport path is the existing
one. **An earlier draft of this line said the codes were new enum members this ADR adds; both halves
are stale** and are corrected here rather than left for a reader to implement twice. `LIMIT_EXCEEDED`
predates this ADR entirely, and the "refused param value" was collapsed into `INVALID_PARAMS` when
1.18 landed — whose comment now carries the refused cases. Nothing in this area adds an enum member.

**A missing required param is not among them.** It is UNSET, and the distinction is the whole point:
"you have not chosen a directory yet" is the ordinary opening state of a navigable panel, and
rejecting the subscription would make the normal case an error. A *refused* value — one the source or
the provenance rules will not accept — is a rejection, because someone asked for something they may
not have. An earlier draft listed the missing case as a reject code and contradicted §1's UNSET.

**Scope identity is canonical by construction (#186).** §3 already defines a scope as the
canonicalised param tuple with each value "in its declared type's canonical form"; this says what that
form is for the one type where it is not the identity, and where the canonicalisation has to happen.
A scope is a map key — `TableScope` is a record over `FieldMap`, and `SourceRuntime` keys `demanded`,
`open`, `materialised` and `scopeStates` by it, as does `DemandCoordinator.bySession` — so two values
denoting the same scope must be `equals` and must hash alike. For `decimal` they are not:
`BigDecimal.equals` compares **scale**, so a client typing `1.50` and a link carrying `1.5` produce two
scopes, the source is opened twice for the same data, and §4's per-scope refresh state is split between
them.

**The canonical form is `new BigDecimal(v.stripTrailingZeros().toPlainString())`**, and the reason it
is not the shorter `stripTrailingZeros()` is that the shorter one does not survive this project's own
decimal wire carrier. `stripTrailingZeros()` gives `100` a **negative scale** (`1E+2`); `FieldValues`
encodes a decimal as `toPlainString()` and decodes it with `new BigDecimal(String)`, so that value
returns as scale-0 `100` and is **not** `equals` to what was sent — reintroducing, at the first wire
crossing, exactly the split identity this rule exists to prevent. Re-parsing the plain string pins a
non-negative scale, which round-trips exactly, is idempotent, and cannot throw beyond the
`NumberFormatException` already caught. It is also the form `Keys`'s composite-key encoder already uses
for group-by and join keys — the same job, identity — so this makes one canonical decimal form in the
codebase rather than a second.

**Canonicalisation happens wherever a scope value is CONSTRUCTED.** That is a property of every such
site, not a list:

- `ScopeParam.coerce`, **inside its existing `try`**. This is not a detail: `stripTrailingZeros()`
  throws `ArithmeticException: Overflow` on a value like `100E+2147483647`, and `coerce` already
  catches `NumberFormatException | ArithmeticException` and fails closed by returning null. Normalising
  after the `switch` would let that escape — out of `ScopeResolver` on a client frame, and out of
  `VirtualScopeChecks.coerceLiteral` → `VirtualScopes.compile` at **reconcile**, taking the whole
  catalog down with an opaque message. That is the #188 failure mode this file already guards fourteen
  lines away.
- **A decoder is a construction site.** Anything rebuilding a scope from a wire value re-applies the
  normalisation; canonicalisation is idempotent, which is what makes that safe rather than a second
  dialect. Nothing does this today — no scope crosses a bus yet — but §3's demand topic is designed to.
- ~~**The `principal` injection is a construction site, and today it bypasses `coerce`.**~~
  **Corrected (#186, recorded #197): it does not.** `ScopeResolver` coerces the injected value and
  applies `permitsValue` to it, exactly as it does a client value. The paragraph below describes the
  state before #186 and is kept for the reasoning, not as current behaviour. `ScopeResolver`
  writes the session value in raw, with no reference to the declared type, so a non-`string` principal
  param holds a `String` against a typed column — never `equals` at any comparison site, and worse than
  inert: a plugin reading it as `params().getLong(...)` takes an `IllegalArgumentException` out of
  `FieldMap.cast`. **The injection therefore goes through `coerce` like every other value, and is
  `permits`-checked like every other value** — today it is neither, so a source's own `values` or
  `pattern` on a principal param is enforced one hop up at the virtual boundary and never at the
  source itself. **A session value that will not coerce is a `SUBSCRIBE_REJECT`, never an omission.**
  That distinction is load-bearing: `VirtualScopeChecks.alwaysPresent` lets an *optional* principal
  param supply a `ref` precisely because "injected whether or not it is required" means it is always
  there, and the natural implementation of a null in this codebase is to skip. Skipping drops the
  principal dimension out of the scope, after which no predicate is built for that column and one
  principal's rows reach another — the fail-open slice 5a's review already found once.

  **The statically decidable half is a RECONCILE rule, not a publish rule**, and §7's promise that
  publish checks a principal param "names a claim the session model defines" is corrected here rather
  than built on. This section already made the ruling for `entitlementParams`: publish validates a
  document on its own and has nothing to ask, so **every rule that joins the document to something
  outside it is a reconcile rule**. The session model is outside it in both senses — there is no claim
  namespace in the server at all today (a session is a subject, a username and roles, and the resolver
  receives only the subject), and what does exist lives in a module the validator cannot see. Placed
  at publish, "refuses a principal param the session model cannot supply" could only ever be the
  hardcoded constant `string`: it would not become numeric-friendly when a claim model lands, it would
  have to be edited — `principal ⇒ string` with a promise attached, which is precisely what this
  bullet says it is not.

  **It is the monolith's reconcile, not the plugin host's.** Naming the `entitlementParams` rule's
  site would have failed twice over: it lives in the plugin host, which cannot see the session model
  any better than the validator can, and its subject is `TableSpec.Param`, which carries no `type` at
  all — so the rule's own input is absent there, and it would have degenerated back to the constant or
  forced an SPI widening this block does not ask for.

  **The rule covers BOTH table kinds, and the hook gets that for free.** It has to: a virtual table
  declares `principal` params too, §5/§6's entitlement chains run through them, and since 5b its
  params ride its handle so the subject is injected exactly as for a source — a virtual `int64`
  principal param would publish clean, reconcile clean, and reject every subscribe for every session.
  An earlier draft split the rule across two homes, `MetadataSourceReconciler` for source tables and
  `VirtualScopeChecks` for virtual ones, because the former skips every non-`source` table on the
  first line of its loop. That split was an artefact of choosing a component that reads *reconciled
  sources*; the hook below reads the **document**, where both kinds declare params the same way and no
  such filter exists. One rule, one implementation, both kinds — which is what §7 wanted and what the
  two-home version would have had to keep in step by hand.

  **The source half gets the same device the virtual half already has: a monolith-side publish hook.**
  Two nearer homes were considered and both fail, in opposite ways. The **source reconciler** cannot
  refuse at all — its `onActivated` catches `RuntimeException` from the parse that reads these very
  declarations and returns after a warning, deliberately, so a partial parse cannot stop a running
  source, and the metadata service then wraps every listener in a second `try`/`catch` that logs and
  continues. A rule placed there is a WARN line: the document activates and the table goes on being
  served with the declaration the rule rejected, which is the "publishes clean, serves nothing"
  outcome the check exists to convert into something the author sees. **`ServedSourceTables.derive`**
  refuses for real but only once: it has a single caller, a `@PostConstruct`, so a republished bad
  declaration is never examined — it activates, the runtime belt rejects every subscribe with the
  author told nothing, and the **next restart fails to boot**. That is better at boot and worse
  afterwards, and this ADR already records why: the served set is derived once, the boot freeze
  tracked as #190. Its reach is partial even then, since four skips precede the params parse, so it
  would see only in-group keyed source tables of the boot document.

  The virtual half does not have this problem because it does not rely on either: `validateVirtualTables`
  is a monolith-side hook that exists precisely because publish, in a module that cannot see the
  monolith, could not perform a check needing the monolith's knowledge — and it is called from both the
  startup path and the publish path. A hook beside it, reading the document's source-table params with
  the session model to hand, gives the source half **publish and startup** with no boot freeze and no
  in-group or keyed filter. That is what makes the pairing in this bullet true rather than nearly true:
  the virtual half refuses at publish, startup and activation; the source half at publish and startup,
  activation being unavailable to it either way. A rule added today then stops depending on #190.

  **"A sibling to `validateVirtualTables`" is the wrong instruction for its shape, though**, and the
  difference decides whether the check runs at all. That method is `private static` and takes only the
  document JSON, because it needs nothing else; this one needs the session model, and a static
  JSON-only method has nowhere to get it. The idiom an implementer would then reach for is the ambient
  one — a static singleton accessor beside a bean, which is how the auth and session components are
  reached — and there is **no ordering guarantee** between such a bean's construction and this class's
  `@PostConstruct`. This same file null-guards exactly that pattern two methods away, for exactly that
  reason. A null guard here would mean the check silently does not run at startup, which is the half
  this placement exists to secure, and a check that cannot fail looks precisely like a check that
  passes.

  So: an **instance** method, with the session-model capability supplied by **constructor injection**,
  which Spring resolves before the dependent bean's `@PostConstruct` and so is guaranteed present on
  the startup path. Explicitly **not** reached through a static singleton accessor. Both halves of that
  sentence are load-bearing — the first is what makes the seam of §7's claim-capability real rather
  than a constant with a promise attached, and the second is what stops it being skipped at boot.

  **What is injected is the one-method capability itself, and deliberately not the auth component.**
  The nearest thing in the codebase that looks like a session model is the auth service, and injecting
  it would be wrong three ways: it cannot answer the question — it validates tokens and yields a
  subject, a username and roles, with no claim namespace and no per-claim type, which is the very gap
  the seam exists to cover; it would couple the metadata publish gate to OIDC configuration; and its
  construction fails on profile misconfiguration, which would put that failure upstream of metadata
  publishing. An implementer who injects it takes all three costs and still writes the constant. The
  injected thing is therefore a dedicated capability answering only *can the session supply this claim,
  and as what type*, whose single implementation today returns `string` for the subject's claim and
  nothing for any other. Being its own bean it depends on nothing, so it raises no construction cycle,
  and it is substitutable in a test — which is what makes the seam verifiable rather than merely
  present, since a test can inject a capability that answers something other than today's constant.

  This applies to the **principal check only**. Site 1's `values` outcome needs none of it: a `values`
  entry is refused on the validator route on every publish, so the skip at `derive` is a belt behind a
  gate that already works. It is the principal check that has no publish route today, which is the
  whole reason it needs the hook.

  **The promise that a numeric claim becomes legal when one exists is not self-executing**, and saying
  where it is not is the difference between a design and a hope. The new home has *potential* access
  to the session model, which the validator did not; it does not have a model to ask, so the first
  implementation is still the literal `string`, one module over. What makes it mechanical is naming
  the seam: the check asks one session-model capability — *can the session supply this claim, and as
  what type* — which is the single place that changes when claims arrive.

  **An unrecognised claim is answered EMPTY, not with a permissive default**, and that is the half that
  makes the gate worth having. A capability answering "string" for every name would green-light a
  `desk` param whose type matches and whose claim the session cannot supply — after which the runtime
  scopes it by user id against a column of desk names, which is the silent case the gate exists to
  refuse. The subject's own claim NAME is a deployment's fact rather than something to guess, so it is
  configured; a deployment whose principal param genuinely is the subject under another name says so
  instead of having its document refused for a spelling.

  The first half of that question is not padding, and leaving it out would have made the seam ratify a
  bug rather than catch it: the resolver injected the session **subject** for every principal param
  whatever claim it named, so of §6's three examples only `tenant_id` could work, and `desk` and
  `region` scoped by user id against a column that means something else. That was **#197**, since
  FIXED — a principal param is now injected with the claim its id names, and the gate below is what
  made the broken declaration unpublishable in the meantime. Filed
  separately because it is a live defect with its own fix and not something this block repairs. It
  bears on the seam's shape, though, which is why it is named here: a capability answering only "what
  type" would pass `desk: string` and leave #197 exactly as it is, while one answering "which claim,
  and as what type" fails it closed at reconcile. This block therefore specifies the check and
  **depends on #197 for it to be worth more than a constant** — until the session can answer a claim
  by name, the honest reconcile rule is the narrower one #197 proposes as its interim.

  It matters because the failure is otherwise invisible: the session supplies exactly one thing today,
  a `String` subject injected for every principal param whatever claim it names, so a `decimal`,
  `int64` or `timestamp` principal param coerces to null for *every* session. The table publishes
  clean, reconciles clean, and every subscribe is rejected — the author never told, the user told
  something they cannot act on. That is the "publishes clean, serves nothing" shape this ADR keeps
  rediscovering, and refusing the declaration at reconcile is what turns it into a message the author
  gets. The runtime reject stays as the belt for a claim whose *value* is dynamic.

  **Both runtime failures are `INVALID_PARAMS`**, and this adds no protocol member. An earlier draft
  routed them to a "refused-value" code §7 promises and to `UNAUTHORIZED`; neither survives contact
  with the shipped enum. There is no refused-value code — §7's sentence naming one is **stale on both
  halves**, since `LIMIT_EXCEEDED` also long predates this ADR, and it is corrected rather than cited.
  And `INVALID_PARAMS`'s own comment already assigns "a value outside the param's declared
  `values`/`pattern`" and "a client-supplied value for a `principal` param" to it, so routing the
  `permits` failure elsewhere would put this document and the proto in disagreement about one case.
  What changes is the **message**, not the code: "invalid params" for a value the client is forbidden
  to supply tells a user their own session identity is something they got wrong. The proto comment
  gains the principal-coercion case, which is the one it does not yet name.

  Keeping the existing code is also what keeps the cross-language claim below true. Adding an enum
  member is a wire change — a minor bump in both languages, the hard-coded version string, and a new
  case in the client's reject mapping — and this rule is otherwise server-only.

  **Adding `permits` to the injection is a lockout, not an empty panel**, and it is a live behaviour
  change rather than a tightening of something already enforced. A `values` or `pattern` on a
  principal param constrains nothing at the source today, so a deployment carrying one has been
  serving sessions the declaration excludes; after this they are rejected. That is the correct reading
  of the declaration, but it changes who can subscribe, so it belongs in the author-facing list below
  and not only in the code.

**A row keeps its own scale, so the comparison is numeric — at every place that makes it.** A row's
decimal comes from the source with the source's scale and is what the client displays (`FieldValues`
renders it with `toPlainString()`), so rows are not normalised. Normalising every `FieldMap` was
rejected for that reason: a price column declared without a `format` would start rendering `1.50` as
`1.5`. `FieldMap.valueEquals` is likewise left alone — it decides *map identity*, where
scale-sensitivity is correct once construction is canonical.

What must change is scope-against-row. There are **five** such comparisons: four built, and one this
ADR designs.

| site | what a mismatch does |
|---|---|
| `SourceIngestBridge.outOfScope` | **drops the row**, before it ever reaches the cache |
| `LastValueCache.inScope` | drives `rows()`, `scopedRows()` and `evictScope()` |
| `VirtualTableService.pinnedRows` | **drops the row at the port** of a literal-pinned virtual input |
| `ScopePredicate` | hides the row from one subscription |
| §3's UI-server topic filter (**not built**) | drops rows the server did demand, or keeps another scope's |

Fixing only `ScopePredicate` changes nothing: the first drops every row whose scale differs, so the
predicate downstream has nothing left to be lenient about, and the panel is as empty as before. `inScope` is
worse than cosmetic in both directions — `scopedRows` returning empty makes each pull refresh diff
against nothing, so `SnapshotDiff` re-upserts the whole scope every cadence tick, and `evictScope`
matching nothing means a released scope's rows are never evicted. `pinnedRows` is the one this
change would actively break if it were missed, and it is why the
enumeration is stated rather than assumed. A `paramMap` `{"literal": "1.50"}` is coerced through
`coerceLiteral` → `coerce`, so canonicalisation lands **on the pin**: demand goes out at `1.5`,
`outOfScope` and `inScope` now admit the source's `1.50` rows numerically — and then the port drops
every one of them. A scoped virtual table with a decimal pin would render permanently empty, with the
ingest path agreeing and the port alone disagreeing, which is the hardest version of this bug to find.
It already refuses to degrade to no filter when a column will not resolve, throwing instead; `matches`
must not throw there either.

The fifth does not exist yet and is named here **so that #205 does not write a fifth spelling of
"equalling a decimal"** in the one module nobody would think to look in.

So the comparison gets **one implementation**: `ScopeValues.matches(rowValue, scopeValue)` in
`webui-common`, beside `FieldMap` and its `valueEquals` — which is the other half of what two field
values being equal means, and is the only home that can also back `RowFilters`, since
`webui-view-engine` depends on `webui-common` alone. Three properties are pinned, because the site
with no schema to consult cannot assume anything about either operand: the numeric branch requires
**both** operands to be `BigDecimal` and compares them with `compareTo`; anything else falls back to
`FieldMap`'s existing `valueEquals`, so a plugin putting a `Double` or a `String` in a decimal column
gets a false rather than a `ClassCastException` thrown out of `emit` while holding the table write
lock; and `matches(null, anything)` is **false**, because `SourceIngestBridge` deliberately treats an
absent column as out of scope and that must survive.

The `filter` channel settled this question already and the other way: `RowFilters` compiles `EQ` on a
decimal column to `compareTo(...) == 0`. Today `params` and `filter` disagree about what equalling a
decimal means, and this is the half that was wrong.

**`float64` is deliberately left alone**, and the reason is the same one, mirrored. An earlier draft
normalised `-0.0` to `0.0` in the scope only. But `RowFilters` compiles a float64 `EQ` through
`Double.compareTo`, and `Double.compare(-0.0, 0.0)` is `-1` — so the `filter` channel keeps the two
apart as well. Normalising only the scope would therefore make `params` and `filter` disagree about
float64 exactly as they currently disagree about decimal: the defect this block exists to remove,
reintroduced in mirror image, on the type with the weakest claim to being a scope key at all. Both
spellings stay distinct scopes, consistent at both ends and consistent with `filter`. (A bespoke
`a == b || (isNaN(a) && isNaN(b))` *would* unify `±0.0` while keeping `NaN` reflexive; it is not
adopted because agreeing with `filter` matters more than agreeing with intuition about zero.)
`int64`, `timestamp` and `bool` have no analogous defect (`exactLong`/`exactBool` are exact). `string`
does — NFC and NFD spellings of one path are two scopes, and slice 7's filesystem source will meet it
— but a string's canonical form is domain knowledge the framework does not have, so it is not
normalised here, by the same reasoning §6 uses to refuse to guess what a param means.

**A constraint constrains the scope, not the text that produced it — and `permits` takes the typed
value.** `values` and `pattern` are checked after coercion, so canonicalisation reaches them: `values:
["1.50"]` would stop admitting `1.5`. If two spellings are one scope, an enumeration admitting one must
admit the other, so for a numeric param a `values` entry is compared **numerically**. That cannot be
done by a `permits(String)` that has already lost the type, and it must not be done by each caller
rendering its own string: there are three — the client trust boundary in `ScopeResolver`, the
`paramMap` literal in `VirtualScopeChecks`, and the **virtual-boundary re-check** in
`VirtualScopeContract` that §6 relies on to stop a virtual param widening a source's constraint. A
caller that forgot would silently disagree with the resolver about what the source may see, which is a
security-relevant divergence and not a rendering nit. So `permits` takes the **typed** value and every
caller becomes a compile error rather than a remembering exercise.

**A `values` entry is compared as a VALUE, not as a rendering.** Both sides are coerced and compared
by the same rule a row is, for every type — not only for `decimal`. Comparing an entry's text to a
rendering of the value is #186's own defect displaced into the constraint layer: `values: ["1"]` on a
`float64` param publishes cleanly and is unambiguous, but the value it enumerates renders as `1.0`, so
the entry could never fire. The same held for `"1e0"`, `"+1.0"`, a padded entry, `[1.0]` on an `int64`
param, and `"TRUE"` on a `bool`. Refusing those at publish would have been the wrong repair — every one
of them says plainly what it means; coercing both sides makes them mean it. Publish still refuses an
entry that will not coerce, which is the separate case of an entry that names nothing at all.

**An integral value is read as ONE grammar on every path, and that grammar is wider than it was.**
Publish validates a `values` entry from its JSON node while the runtime re-reads it as text, so `[1.0]`
arrived as a `Double` at one end and the string `"1.0"` at the other; reading both through `BigDecimal`
is what makes them agree. The cost is that exponent forms and bare decimal points come along with the
one case that had to work — `"1e3"` and `"0."` now denote longs where `Long.valueOf` refused them, on
the wire and for `timestamp` as well. Stated rather than left as a side effect: every accepted spelling
denotes exactly one long, and one that does not is still refused.

**Client-controlled numeric text is bounded at the WIRE-DECODE boundary, before it is parsed**, and
the placement is the whole rule. A param's declared type is not known where the carrier is decoded — a
client may send an `int64` param as a **decimal** carrier — so a bound applied inside a type's own
coercion is walked around by choosing a different spelling of the same value. Measured: with the bound
only in the integral coercion, an `int64` param still took **25.6 seconds** through the decimal
carrier. A bound is a bound only if it cannot be bypassed by re-spelling.

This is also why the existing precision/scale bound on a decimal's canonical form does not cover it:
that bounds what the value **is**, and can only be applied to a value already built, while the cost is
in **reading** it. The two answer different questions and the codebase needs both.

**The text of an integral value is bounded before it is parsed**, which is not a validation nicety but
the price of that agreement. `Long.valueOf` fails fast on overflow; `BigDecimal` builds the whole
number first, and a client controls that text on the wire — measured, a million digits costs 2ms
through one and **14.4 seconds** through the other. The frame cap bounds the input but not the
amplification, so the length is checked first. Its test asserts by TIME, because a test that only
checked the rejection would pass just as well with the amplifier still in place.

**A non-finite `float64` is refused wherever it arrives**, which is a deliberate tightening of the wire
path. Before, a client sending `Infinity` got an Infinity scope: no source produces such a row, so the
panel rendered empty with nothing said, while the *literal* path already refused the same value (#188).
Putting the check in the coercion rather than in a JSON-kind rule is what makes the two agree — a kind
rule can only ever inspect a JSON number, so it refused the harmless spelling `"1.5"` while admitting
the harmful `"Infinity"`.

**A `values` entry is validated by the same coercion as a value, which for `decimal` means the string
form.** "Numeric" here means *parses as the declared type* — not "is a JSON number". The distinction
is the one slice 5a already made for `paramMap` literals and for the same
reason: a JSON document is read by a plain `ObjectMapper`, so `1.50` is a **double** before anything
here sees it and the scale is already gone — `values: [12345678901234567890.12345]` would become
`1.2345678901234567E19`, an enumeration entry the author never wrote. A `decimal` entry therefore takes
the string form exactly as a `decimal` literal does, and publish rejects an entry that does not coerce,
naming it.

**The kind check and the coercion are one rule, and they move together into the module publish can
reach.** Both live in the serving tier today and publish can call neither: the metadata module that
validates a declaration depends on neither `webui-monolith-app`, where `coerce` lives, nor
`webui-common` — which is also why this is movable at all, since the coercion is `Object → Object` over
JDK types and drags nothing with it. Stating the rule as "checked by `coerce` itself" would have bought
a second coercion in the validator, which is #138 verbatim in the very paragraph citing slice 5a's fix
for it.

**Three callers, and the third takes only half.** The two document paths — a `values` entry and a
`paramMap` literal — take kind check *and* coercion. The **wire** path takes the coercion alone and
must stay kind-free, deliberately: a client sends a pid as the text `4821` for an `int64` param, and
every param arrives as a string, so a kind check there would refuse the ordinary case. The type system
happens to prevent the dangerous misreading — the kind check takes a `JsonNode` and the wire path
holds a `FieldValue` — but the sentence is written out because "one rule, both callers delegate" is
the shape that invites someone to add the third. Two things travel with the move: the switch cannot
take a `ScopeParam`, since the metadata module cannot see the serving tier, so it takes the declared
**type string**; and `coerceLiteral`'s two rationales — the leniency note that explains why the wire
path is exempt, and the #186 decimal-string note — go with it, or the moved code keeps the rule and
loses the argument for it.

Moving only the coercion would have been worse than leaving it, because **coercion is not what catches
this paragraph's own example.** `12345678901234567890.12345` reaches `ScopeParam.of` as a Jackson
`DoubleNode`, is read with `asText()` as `"1.2345678901234567E19"`, and coerces to a perfectly valid
`BigDecimal` — precision 17, scale −3, comfortably inside the bound below. It is *admitted*. The only
rule that refuses it is the **JSON-kind** rule, which is the half that does the work. So the metadata
module owns **kind check and coercion together**, the serving tier delegates to it, and publish refuses
an entry whose JSON kind its declared type does not admit as well as one that will not coerce.

**The kind rule already exists and is not rewritten here — it is moved.** `coerceLiteral`'s kind
switch, together with the raw-extraction switch beside it, *is* the rule "which JSON kinds express this
declared type", asked about a `paramMap` literal; a `values` entry is the same question about a
different member. Writing the kinds out again as a second list is how the two ends drift, and the
second list was already wrong where it mattered: it said `float64` accepts "a JSON number", while
`coerceLiteral` requires `isNumber() && Double.isFinite(...)`, citing #188. The difference is
reachable — `1e400` parses to a JSON number whose double is `Infinity`, which `coerce` returns
**non-null**, so a `values: [1e400]` entry would have been admitted as an `Infinity` enumeration member
while `{"literal": 1e400}` on the same param was refused. So both callers delegate to the one switch,
which keeps the stricter finiteness clause.

**A `values` entry takes a NARROWER kind rule than a literal**, though, because the two are not quite
the same question: an entry *enumerates* permissible values where a literal *substitutes* one, so the
kind only has to be pinned where it destroys information the entry cannot recover. It does for
`decimal`, whose scale is gone the moment JSON parses a number, and for `float64`, where a JSON number
can be non-finite. It does not for the rest — a JSON `7` on a `string` param is unambiguously `"7"`, and
a JSON `"4821"` on an int64 param coerces exactly. Reusing the literal's switch whole would therefore be
an **unversioned tightening** of documents that publish cleanly today, and for a bundled document that
is not a publish error but a server that will not boot. The coercion still runs for every type, which
is what decides whether an entry can match anything at all.

Publish rejecting an entry does not by itself make the runtime safe, and saying so would be the exact
sentence shape this block corrects further down. Reconcile does not assume publish ran — it falls to
the weakest claim when the two ends drift — so the runtime direction is stated too. Dropping the entry
is the reading an implementer reaches for and the wrong one: it shrinks an enumeration silently, and
the constraint must never *widen* to "unconstrained" either, because that is fail-open precisely at the
`VirtualScopeContract` boundary §6 relies on.

"The parse that builds the declaration" is **three** call sites in two subsystems, and they do not have
one outcome between them, so each is named. **All three rest on a channel that does not exist yet**:
the parse returns a declaration and has no way to tell any caller it failed, so each outcome below is
also a request for that channel — this is the part an implementer would otherwise discover only after
restructuring three call sites.

- **The served-source parse.** The table must not be put into `served` at all. Note this needs a
  change of *order*, not just a branch: the write happens before the params are parsed, so at the
  point this failure is discovered the entry is already in. The params parse moves ahead of the write.
  It must not be the *other* reading, which is to drop only the params entry and leave the table
  served: `ScopeResolver` would then take its declares-no-params path, accept an empty wire scope, and
  `ScopePredicate` would build no membership predicate. That is a live leak rather than a narrowing,
  and it is reachable today for any table whose only param is `principal`, since a client sends
  nothing for one by design.
- **The virtual pipeline parse.** This one **throws, and should keep throwing** — two earlier drafts
  got this wrong in opposite directions, because one throw has **three** consumers whose outcomes
  differ from each other more than the throw does:
  - **At startup**, the bundled document is validated from a `@PostConstruct`, so a refusal fails the
    Spring context and **the monolith does not boot**. This is the severe one and the easiest to miss,
    since it is the only consumer whose failure is not about a table at all.
  - **At publish**, the parse runs on the publishing thread and its exception becomes a validation
    error naming the table, leaving the active version untouched. That is exactly the refusal this
    rule wants, and it is wired today.
  - **At activation**, the same parse is catalog-wide: one bad table stops unrelated virtual tables
    being served, and the catch then keeps the previous activation, so a republish introducing the bad
    entry leaves the **old declaration serving** with its old constraint.

  So "collect instead of throwing" would have moved a `values` failure out of the refusal that works
  and into the path that does not. The throw was never the defect. (`instantiate` is a different
  mechanism at a different time: it isolates `pinnedRows` at instantiation, not the parser at parse.)

  **#188 is a prerequisite for the third consumer only, and it is latent rather than standing.**
  Publish and startup both already refuse and name the table, so every document arriving through either
  is correctly refused with no help from #188. What #188 would buy is the case where a document reaches
  activation without this server having published it — and that case has **no route today**: publishing
  *is* activation (one call validates, stores and activates), it is reachable only from the two hooked
  call sites, and the store is a process-local in-memory map, so no peer can publish into it. With both
  hooks in place, every document that becomes active has been examined by both halves. The dependency
  becomes real when the store becomes shared — the SQL-backed replacement its own javadoc anticipates,
  or metadata crossing processes — which is the point at which to treat #188 as blocking and not
  before.
- **The source-params oracle the virtual catalog reads.** This one serves no source table and so
  cannot unserve one — but it is *inside the same parse* as the bullet above, so it has those same
  three consumers and not an action of its own. An earlier draft said the only thing available here
  was refusing the virtual tables that read it; that is the one action no consumer performs, and it
  would have sent an implementer building selective refusal of dependents that this site cannot
  express, since it throws one frame below `compile` in an uncontained loop. Honestly stated: publish
  and startup refuse with the table named, activation is catalog-wide until #188, and selective
  refusal of the dependent virtual tables is **not available here**.

A `pattern` on a **`decimal`** param matches the canonical **`toPlainString()`** form — pinned
explicitly, because all three callers use `String.valueOf` today and the two differ on exactly the
values in question: canonical `0.0000001` renders as `1E-7` through `toString()` and `0.0000001`
through `toPlainString()`. Widening `permits` without pinning the rendering would hand each caller the
choice this change exists to remove. `int64`, `float64` and `timestamp` have no `toPlainString()` and
are unchanged from `String.valueOf` — said out loud, because a rule pinned for one type of four is
half-pinned, which is how the callers drift apart again. An author who needs to constrain the spelling
of a number wants a `string` param.

**A decimal param's magnitude is bounded in `coerce`, before anything renders it.** §6 says a param is
untrusted input, and `new BigDecimal("1E+2000000000")` is thirteen bytes on the wire whose
`toPlainString()` is a two-billion-character string. Today's `String.valueOf` keeps the compact
scientific form and is cheap; canonicalising through `toPlainString()` turns that into an amplifier on
every subscribe, whether or not a `pattern` is declared. The bound is on **precision ≤ 128 digits and
|scale| ≤ 128** — a number rather than an adjective, so the two gates cannot pick different ones, and
on the *magnitude of the scale in both directions* because that is what the attack uses: `1E+2000000000`
has precision 1, and `stripTrailingZeros()` does not throw on it. The bound is checked **between the strip and the
render**, and that operand is pinned as deliberately as the number. After the *strip*, because
stripping neither expands digits nor throws on the amplifying value, and because checking after it lets
a spelling the canonical form erases through — `1.` followed by 130 zeros has scale 131 and is just
`1`. But before the *render*, because `toPlainString()` is the amplifier itself: bounding "after
canonicalisation" means after the two-billion-character string has already been built, which is an
OutOfMemoryError rather than a rejection. An earlier draft of this sentence said exactly that, and the
implementation followed it faithfully into a heap exhaustion the first time the test ran. A param must be a key column and is a
user-supplied identity value, so this rejects nothing legitimate; a source's own high-scale `NUMERIC`
is a row concern, and rows are explicitly not normalised here. The refusal carries **its own message** —
a value refused for magnitude is not "not a decimal", and `VirtualScopeChecks`'s existing "which its
literal … is not" would be a lie about a value that is plainly a decimal.

This bounds the **decimal amplification only**. §3's promised maximum canonicalised param byte length
remains unimplemented, and `string` — the default type, and the motivating `dir` — is still unbounded,
so §7's param-size limit stays explicitly open rather than quietly discharged by a rule that covers one
type. Saying otherwise is the sentence shape §6 warns about: the one that leaves a check unwritten
because it sounds like it already happened.

**Cross-language: this rule is server-only, and deliberately.** The client's param model carries only
`{id, column, required}` and params travel as strings; there is no `values`/`pattern` fixture under
`metadata/vectors/`. Nothing drifts today. Recorded so the first client-side `values` control is pinned
by a shared fixture rather than reimplemented, per the standing convention.

**The new publish refusals apply from the current minor**, unfenced: no document in the repo declares a
`values` entry that would now be refused, so nothing could have relied on the looser reading, and a
fence added later would be harder to remove than to never add.

For the **bundled** documents that is not a compatibility observation but an **acceptance criterion of
this slice**, because their consumer is the startup one: a bundled document any new rule refuses does
not produce a publish error, it stops the server booting.

**Three routes reach that consumer, and the `values` rules take the one the virtual-parse bullet does
not describe.** `publishBundled` calls `repository.publish`, which runs the whole validator — so every
refusal added in the param declaration checks reaches the boot without going near
`VirtualTableSpecParser`. The third is `MarketDataBackend.start()`, also a `@PostConstruct`, which
calls `ServedSourceTables.derive` unguarded and documents the consequence: a broken definition throws
there and aborts boot. That is the route site 1's outcome sits on, and it is named because "the table
must not be put into `served` at all" is one step from a throw that stops the monolith — and because it
is where the source half of the principal check can refuse for real. Four rules in this block can
refuse there: the `values` JSON-kind rule and the
`values` coercion rule by that route, and the decimal magnitude bound (through a `paramMap` literal) and
the principal reconcile check by the virtual-parse route. So the property to assert is not "no bundled
document declares `values` or `pattern`" — that covers two of the four — but **no bundled document
declares a param, `values` entry or `paramMap` literal that any of these four rules would refuse**.

The good news is that the enforcing test already exists and does not need inventing:
`BundledMetadataValidityTest` validates all three bundled documents through `MetadataValidator`,
parameterised over the set, and says in its own javadoc that it exists so a regression "fails here fast
instead of at boot". The validator route is therefore covered the moment these rules land in it. What
that test does **not** run is `validateVirtualTables` — the validator lives in a module that cannot
reach the parser — so the two virtual-parse rules are covered by three unrelated accidents instead: the
default profile through the `@SpringBootTest` contexts, `demo` through its profile test, and
`demo-system` through the one test that parses it directly. Every document is covered; nothing is
missing today. The problem is that it is three coincidences rather than one list, so **the next string
added to the parameterised set gets half the gate automatically and the other half only if someone
remembers**. Extending that existing test to run the virtual parse too is the cheap close, and is this
slice's acceptance criterion rather than a new suite.

Today the question is moot and worth recording as measured rather than assumed: of the three bundled
documents the only param declared anywhere is `demo-system`'s `threads.pid` (`int64`, required), with no
`provenance`, `values`, `pattern` or `paramMap` literal in any of them.

**This slice updates doc 07**, which is where an author reads what these declarations mean, with all
six author-visible rules: the numeric-`values` rule and the JSON kind each declared type admits for an
entry; the canonical form a `pattern` matches; the decimal magnitude bound; the requirement that a
`principal` param's session value coerce to its declared type, which is the one an author is likeliest
to get wrong; that a `values` or `pattern` on a `principal` param now **locks out** a session it
excludes, where before it constrained nothing; and the correction that publish constrains the
**declaration** while the server validates the **value**. The `values` rules are scoped to **table**
params where doc 07 documents them: a command
param also has a `values` member, which is enum-only and string-compared and pinned cross-language by
its own fixture, and one word covering both is how the two would quietly converge. Doc 07's current sentence
("which publish enforces so the source never sees anything else") is verbatim the claim §6 already
records as wrong.

## Consequences

**Positive.** A source can be asked for what is needed rather than everything, which is what makes a
filesystem, a large database table, or any naturally-scoped source viable at all. A pull-based source
becomes a single method with no lifecycle. The client half is already built, so most of this is below
the protocol.

**Negative.** Two channels reaching a source is a teaching burden, and a second axis — obligatory or
not — crosses both; §1's test reduces it but does not remove it. Demand's value grows with concurrent
scopes, and every scope change republishes a table's whole set. A scope-keyed materialisation needs
explicit eviction and explicit limits, which is new operational surface with numbers an operator has to
choose. A pull source's freshness becomes a property of its triggers rather than of the data, which is
a thing to explain in a panel rather than a thing that is simply true. And **param provenance is a new
concept an app author must get right**: declaring an entitlement-bearing param as `client` rather than
`principal` is a mistake the framework cannot detect, only refuse to make silently.

**Not addressed.** Paging *within* a scope — a directory with a million entries is still a whole
materialisation, and `Capability.QUERY` with its cursor is the existing answer for that shape. Nor
partial refresh: a re-materialisation reads a whole scope, and a scope is therefore the unit of both
demand and refresh, which is a deliberate simplification and the reason a scope should be small enough
to re-read.

## Implementation slices

1. **The SPI and the source half.** `SubscriptionRequest` **and `SnapshotRequest.params`** — both
   entry points, because a pull source reaches the second and only the second (§2) — the widened
   `subscribe`, `Subscription.repoint`,
   the reconcile refusal and descriptor declaration, and the metadata `params` declaration with its
   publish validation, provenance rules and limits.

   **Slice 1 carries no param VALUES, anywhere.** An earlier draft of this paragraph said a scoped
   source was "genuinely driven end-to-end in the monolith", and that was wrong — it was written from
   the SPI's shape rather than from the call path. A source learns of demand only through the
   transport's `DemandView`, which is a `Set<String>` of table ids; nothing in it can carry a scope, so
   `SourceRuntime` calls the *unscoped* `subscribe` and no plugin receives params in any deployment.
   What slice 1 actually delivers is the vocabulary and the refusals: a table can *declare* params,
   publish checks them, and a source whose plugin cannot honour them will not start. That is worth
   having on its own — it makes the later slices unable to ship a scoped table that was never
   serveable — but it is not a working scoped source, and saying otherwise would have someone deploy
   it and find out.
2. **Scoped demand, in process.** The value path, and the slice that makes the SPI added above
   reachable: a `TableScope` (table id + params) as the unit of demand, a scoped `DemandView` that the
   in-process transport implements, a `DemandRouter` that fans scopes rather than table ids, a
   `SourceRuntime` whose open streams are keyed by scope, and the widened `subscribe` finally called
   with the scope's params.

   **Per scope, not per table with a re-point.** Two viewers on two directories need both scopes live
   at once, which one stream cannot represent; `repoint` stays what §4 says it is — the atomic
   re-scope of one logical subscription, told to the client so it drops selection and scroll — and is
   *not* the primitive an aggregate demand union is reconciled through. A router that tried to infer a
   re-point from a set difference would be guessing which of two scope changes was the "same" viewer.

   **A scope's identity is its params, and a subset is not a disjointness proof.** §3's key rules make
   two scopes disjoint when both name the same params — but a scope is a map, and `{dir:/home}` is a
   subset of `{dir:/home, depth:2}`, so releasing the broader one would match and evict the narrower
   one's rows while it is still open. Eviction therefore asks what is *still held* rather than
   reasoning about shapes: a row goes only when no retained scope claims it.

   **A row that cannot be attributed to a scope is refused at ingest.** §3 requires every param to be a
   column so a row's scope is derivable; a row of a scoped table that omits one belongs to no scope,
   would never be evicted, and would sit in whole-table snapshots attributable to nobody — a leak
   outliving every subscription that could explain it. The plugin is broken, so the row is dropped and
   said so, which makes the rule enforced rather than assumed.

   **Scope lifecycle comes with it, because a shared cache outlives a scope.** All scopes of a table
   share one last-value cache (safe: §3's key rules mean two scopes' rows cannot collide), so a
   snapshot must be *filtered* to the requesting scope and the last release of a scope must *evict*
   that scope's rows. Without both, releasing `/etc` and opening `/home` serves `/etc`'s rows to the
   new subscriber, and a table's memory bound becomes a navigation-history bound. Scope membership is
   decided by the param **columns in a row's fields**, never by its `RecordKey` — the key is an opaque
   plugin-chosen string, which is exactly why §3 requires every param to be a column.

   **Where this slice stops, stated so it is not rediscovered.** It makes the *adapter tier*
   scope-driven: demand carries scopes, and a source is subscribed, snapshotted and evicted per scope.
   It does not add the production caller that turns a client's view params into demanded scopes —
   `Subscribe` carries no `params` field, and today demand is computed from metadata rather than from
   any client subscription at all. So the values a source receives here come from whoever calls
   `DemandPublisher`, which in production is still the metadata-derived set. Wiring a client's params
   through to demand is the next slice, and until it lands this one must not be described as a scoped
   source driven by a user.

   **And nobody fakes it — not Kafka, not a bare-table demand.** The default `demandedScopes()`
   derived from a binary union is honest only for a table that declares no params; inventing an empty
   scope for one that does would hand a source a scope it never asked for. Until #205 carries scope
   sets, a Kafka deployment suppresses rather than approximates demand for a parameterised table — and
   the same rule applies to a caller that declares demand as bare table ids, wherever it lives. The
   filter belongs at the single point every demand path converges on, not at each caller: guarding one
   leaves the other open, and the other is the one production uses.
3. **The scope origin: a client's params become demand — with the caller that proves it.**

   Two landings, **3a** and **3b**. Everything below is 3a except where marked, because 3a is the set
   that is correct on its own: the wire, the narrowing, the guards and a caller. 3b is the pair that
   cannot be specified yet — see the end.

   Slice 2
   made the adapter tier scope-driven and left the values coming from whoever calls
   `DemandPublisher`, which in production is a metadata-derived set that knows nothing about any
   client. This slice connects the ends.

   **It ships its caller, and that is not a nicety.** As first drafted this slice was a wire field and
   a demand rework, and the design gate established that on the day it merged *nothing in production
   could supply a param*: no shipped app declares a source-table `params` (all three declare only
   command params), no plugin has widened `subscribe`, and — the part that makes it unfalsifiable —
   view params are publish-valid on a `record` view and **nowhere else**, while the motivating case is
   a *listing*. Every gate would have stayed green because nothing would have changed behaviour. That
   is slice 1's defect one altitude up, so the slice is re-cut around a real caller: **view `params`
   widen to `table` views** (ADR-0033 §5 already wrote the rule — a param scope is the view's base
   scope, with a user filter ANDed onto it — so this is an amendment plus a version gate), and one
   parameterised source table on a widened demo plugin, with a view that sets the param. The
   acceptance test is that *the source received the user's value*, with a second scope live at the
   same time.

   **`Subscribe` gains `params`; `SubscribeUpdate` does not.** An additive SWP minor, **capability-
   gated** like every comparable addition (`locate`, `range`, `action-params`) — because version skew
   here is a wrong answer rather than a degradation: proto3 drops an unknown field, so a params-capable
   client talking to a server that ignores them would be served another directory's files.

   **Missing a required param stays UNSET; a SUBSCRIBE that arrives without one is a different
   event.** An earlier draft of this slice made the missing value a `SUBSCRIBE_REJECT`, which
   contradicts §7 and the testing list, and would have turned the ordinary "nothing selected yet"
   state into an error. UNSET is a CLIENT state: a client with no value does not subscribe, so the
   server does not normally see this at all. What the server *can* see is a wire SUBSCRIBE that names
   a table with a required param and carries no value for it — from a client too old to know about
   params, or a broken one — and that is the case which rejects, because the only alternative is to
   serve the table unscoped. Two different situations that an earlier draft had collapsed into one
   word. `SubscribeUpdate` is deliberately left alone —
   the record view already re-scopes by fresh SUBSCRIBE and says why (a filter update yields no fresh
   `SUBSCRIBED` echo, so the one signal separating *loading* from *not-found* never arrives), a proto3
   map has no presence so "absent" and "empty" are the same bytes, and the worker fills unspecified
   dimensions from a remembered spec — so a `params` field there would silently re-scope a
   subscription to nothing on the next sort change. Adding a field with no sender is the thing this
   ADR keeps being corrected for.

   **Params both demand AND narrow.** Moving a record view's param clauses out of `filter` and into
   `params` would delete the subscription's only membership predicate: a UI server's
   `MaterializedTable` holds the union of every scope of that table it has demanded (§3 says so), so
   the view would see another scope's rows and — for a record view, whose whole contract is one row —
   render one record under another's identity. So the server derives an equality predicate over the
   param columns for the subscription's view, ANDed with the user's filter. This is *not* the
   push-down §1 rejects: the param still travels to the source as a contract. It is the consumer-side
   separation §3 requires, made explicit. It is derivable precisely because every param is a column.

   **And the predicate is not enough on its own, because it protects the wrong subscription.** A
   source that answers with rows outside the scope it was asked for — a bug, or a source that ignored
   its params — puts them in the table's SHARED cache, where they are indistinguishable from rows
   another subscriber legitimately demanded. The view predicate hides them from the subscription that
   caused the contamination and does nothing for the one that then reads them as its own data. So a
   scoped stream also DROPS rows whose param columns disagree with the scope it was opened for, at the
   only point that still knows which scope that was. For the two to compare equal, a value is
   canonicalised once, before it becomes demand: the value demanded and the value a row carries have
   to be the same fact, not two spellings of it.

   **Demand becomes a union, not a replacement.** Today's demand is the served sources ∪ every virtual
   table's physical-source closure, and that closure exists because a virtual table reads physical
   tables *through taps, with no client subscription on them*. Replacing it with open subscriptions
   would stop every virtual table's input being produced — the history tables would stop accruing
   whenever no panel was open. So demand is **metadata-derived for unparameterised tables ∪
   open-subscription scopes for parameterised tables**, which is byte-identical to today's set until a
   table declares params. A single `DemandCoordinator` is the **sole writer** to `DemandPublisher`
   (which is a full-set replace per UI server, so two independent writers would clobber each other
   last-writer-wins); metadata becomes a contributor to it rather than a publisher, and the session
   layer contributes `(sessionId, subId) → TableScope`. Release is hooked where sessions actually
   converge, not only at the tidy exit: a session that ends without dropping its subs must not leak
   its scopes.

   **Publishing is coalesced.** Demand listeners run inline and the router's fan-out is per source, so
   publishing on every subscribe/unsubscribe would run a full reconcile on the session thread — and a
   view re-subscribes on *every* param change. The coordinator marks dirty and publishes from one
   scheduled task with a short linger, and because a full-set replace must never be reordered, that
   task is single-threaded and always publishes a final state.

   **The runtime half of §6 and §7 lands here, because here is where a user's value first exists.**
   A `values` or `pattern` constraint is checked against the *incoming* value; a `principal` param's
   value is injected from the session and a client-supplied one is **rejected, not overridden**; a
   `literal` is injected — which it was not: the `value` member a literal needs to be injected FROM
   arrived with #187 at metadataVersion 1.21, so until then this line described the half that shipped
   and the half that did not. With them come the caps §3 names — scopes per session, canonicalised param
   bytes, demand-value size — because without them a client opens unbounded scopes and therefore
   unbounded source subscriptions. Splitting these out would ship the first slice where a user value
   reaches a source with the guards in a later one, which is a hole, not a smaller slice.

   **Two publish rules that §7 describes and no code implements** also land here, and they are why the
   client's param/filter split is safe to rely on: a view bound to a table with a required param must
   supply it, and a `filter` referencing a param column is a category error. `MetadataValidator`
   already collects each table's declared params for exactly this and currently reads them nowhere —
   slice-1 residue of the kind slice 1 was rewritten to stop claiming.

   **What a scope binds to is the COLUMN, not the name.** A view param is keyed by an author-chosen
   name and declares which column it scopes; a table param has an id and an optional `column`
   defaulting to it. Joining on the name would silently mis-map a view param named `process` that
   scopes `pid` — it would quietly stay a filter and the source would never be scoped at all. The
   mapping is total and unambiguous by construction, because every param is a key column and a record
   view must scope every key column exactly once.

   **The runtime types have to carry both names, and one of them did not.** A value travels by param
   id; a row is examined by column. `TableSpec.Param` originally kept only the id, so a table
   declaring `{"id": "directory", "column": "dir"}` — which publish accepts, and a test asserts —
   had every row dropped by the attribution guard, because the adapter asked for a field called
   `directory` that no row carries. A table that published cleanly served nothing. Fixed ahead of this
   slice, since it is a defect in merged code rather than a thing slice 3 introduces.


   **Deferred from this slice, and refused rather than approximated:** a **virtual** table whose
   physical-source closure contains a parameterised table is a *reconcile error* naming the table and
   the param, until slice 5 makes a scope travel through. Serving it from whatever scope another
   session happened to demand is the failure this refusal exists to prevent.

   **It must be an error, not the silent filter that exists today.** Demand currently publishes bare
   table ids for a virtual table's closure, and slice 2 makes the adapter *drop* unscoped demand for a
   parameterised table with a warning. That is the right default for a caller that cannot name a
   scope, and the wrong answer here: the virtual table would simply never be fed, and the only
   evidence would be a log line. The union in this slice is well-defined precisely because this case
   fails at reconcile, before any demand is published.
   **3b — the two that need a materialisation-complete signal first.** Both were written into 3a and
   taken back out, because neither is implementable against what exists:

   - **A cold scope's first paint.** A subscription to a scope nobody has demanded yet is answered
     from a materialisation that is still empty, so `total_rows` is 0 — and for a record view that 0
     is a *boundary signal* meaning "no such record", not a statistic. "Hold until the scope's first
     materialisation completes" sounds like the answer and is not one: a view seeds immediately from
     current rows and the echo is sent immediately, so **a valid empty directory and a scope that has
     not materialised yet are the same bytes**. The fix needs a per-scope materialised/complete bit or
     a source acknowledgement — a new signal, not a new rule — and inventing one under a deadline
     would recreate the loading-versus-not-found ambiguity ADR-0033 already paid to remove.
   - **Release grace.** A released scope lingering a few seconds, so navigating away and back does not
     tear down and re-open the source, is a deliberate deviation from §3's "demand releases on last
     unsubscribe". It belongs in the coordinator and means *keep publishing the scope until the grace
     expires* — so the adapter's eviction fires once, late, when demand actually drops. Putting the
     grace at the adapter instead would desynchronise a source's lifetime from its cache eviction,
     which is the one thing slice 2 spent its review getting to line up.

   *3b as designed, after 5c-i changed its footing — and CUT IN TWO.* Both halves were blocked on "a
   per-scope materialised/complete bit — a new signal, not a new rule". Slice 5c-i built that bit:
   `ScopeState.UNREAD` distinguishes "nothing is cut" from "nothing has looked". What was still
   missing is a WIRE ENCODING, because `SUB_STATE` carried a boolean and the third value was
   expressed as SILENCE. **3b-i** gives it one. **3b-ii** is the release grace, which shares nothing
   with it but a deferral: a different state machine, its own timers, its own tests.

   **3b-i — the ambiguity, exactly.** A record view decides at the echo: `totalRows === 0` means
   `not-found`. For a scope nobody has demanded yet the materialisation is empty, so a valid empty
   directory and a scope that has not been read are the same bytes — the loading-versus-not-found
   ambiguity ADR-0033 already paid to remove, arriving by a different route.

   **`SUB_STATE` gains `pending`, and case 3 stops being silence.** 5c-ii's aggregation already
   computes three outcomes; the third was unsendable and therefore silent. It now goes out as
   `{pending: true}`.

   **And the second field DISSOLVES the three-valued cascade rather than encoding it.** 5c-ii ranked
   its three outcomes — truncation wins, then unknown, then whole — because ONE boolean had to carry
   them and a precedence was the only way. With two fields there is nothing to rank: they are
   independent facts about the read set, computed side by side.

   - `incomplete` — some read scope reported TRUNCATED. Unchanged.
   - `pending` — some read scope is UNKNOWN: unread, absent, on an unresolved route, or on a table
     this activation cannot classify.

   That is strictly more honest than the cascade, which reported `pending: false` whenever a
   truncation won — losing the unknown side of a case-1 answer. A truncated prefix beside an input
   that has not spoken is BOTH, and now says so.

   **What `pending` MEANS, stated so it cannot be implemented narrowly: the subscription lacks the
   authority to treat zero rows as final.** Not "nothing has reported" — too narrow, and it fails
   OPEN on the mixed case where one route reported whole and another is unresolved. ANY unknown in
   the read set removes the authority. A push read set, and a virtual table over none, have it and
   greet `{pending: false}`; a NEITHER read set and an unresolved one do not.

   **The legacy projection, which reproduces today exactly.** Below 1.21 the frame carries only
   `incomplete`, so it is sent when `incomplete || !pending` and withheld otherwise — silence
   precisely when something is unknown and nothing is cut, which is 5c-ii's case 3 and today's
   behaviour, including the mixed case a 1.20 client already sees as `true`.

   **TWO compatibility directions, and the first draft handled neither.**

   *Old client, new server.* A 1.20 client discards an unknown field and reads
   `{incomplete: false, pending: true}` as `{incomplete: false}` — CLEARING a truncation it holds, in
   precisely the case 5c-i and 5c-ii preserved by staying silent. So below 1.21 case 3 keeps its
   silence AND there is no forced greeting: an old client sees exactly what it sees today, transitions
   only. The gate must take the negotiated minor and the write under one lock, as `sendIfMinorAtLeast`
   does — but NOT that helper, which sends RETAINED, appending to the resume buffer. `SUB_STATE` is
   unretained by design, because a replayed data state delivers a claim that has since expired. 3b-i
   adds the unretained, minor-gated primitive that does not exist yet.

   *New client, old server.* A 1.21 client against a 1.20 server is never sent a greeting and never
   sees `pending`, so a record view that waits for authority waits forever — every valid empty
   subscription stuck LOADING. The client therefore gates on a CAPABILITY, which is what `WELCOME`
   carries them for. `sub-state-pending` joins the list beside `locate`, `table-params` and
   `refresh`, for the reason that list exists — "a future feature adds a capability without a
   version-number lookup table".

   **And the gate is TRI-STATE, because absent also means "not yet".** Capabilities are empty while
   connecting, not only on an old server — a trap this client has documented once already beside
   `table-params`. A record view that samples before `WELCOME` would take the legacy path against a
   capable server and render `not-found` during exactly the cold paint this slice exists to fix. So:
   UNKNOWN while connecting, legacy once connected WITHOUT it, the new machine once connected WITH
   it — latched per subscription generation, so a view does not change machines underneath itself.

   **The capability names the whole contract, not a field.** `RESUMED` carries no capability list and
   the worker reuses the set from the previous `WELCOME`, so whatever it promised must still hold
   after a resume. `sub-state-pending` therefore means all three of: the widened `SUB_STATE`, the
   forced greeting after `SUBSCRIBED`, and the unconditional first data-state re-assert on resume. A
   server that cannot preserve that across a resume must refuse the resume and send a fresh
   `WELCOME` rather than silently honour a guarantee it no longer offers.

   **And that refusal must END the old session, not merely decline it.** Today a null resume means
   unknown, expired, foreign or already torn down, and the endpoint falls through to creating a
   fresh one — correct, because in every one of those cases there is nothing left to release. A
   capability-contract refusal is the first reason to decline a resume for a session that is still
   VALID and still holds subscriptions, scopes and demand; returning the same naked null would leave
   all of it alive until retention expires, feeding sources for a client that has moved to a new
   session. So the two answers are distinguished — "no such session" from "valid, but I cannot
   honour what it was promised" — and the second releases the old session's resources before the
   fresh `WELCOME` goes out. (Unreachable in a single-process deployment, where one server answers
   every resume with the same capabilities; it is written down because #205 is where a resume can
   land on a different build.)

   **The GREETING becomes unconditional, for a capable client.** A client cannot wait for a positive
   signal that may never come: silence means "fine" for a push table and "not yet" for a cold pull
   scope, and nothing on the wire tells the two apart. So every 1.21 subscription is told its data
   state once, right after `SUBSCRIBED`, even when it equals the default; every later send keeps 4c's
   suppression. That reverses 4c's "a whole scope is sent NOTHING" for the greeting alone, and the
   reason it is safe is the reason it is now useful: with `pending` on the wire,
   `{incomplete: false, pending: false}` is not "nothing to say" — it is "these rows are whole and
   something has looked", which is the fact a record view needs before it may say `not-found`.

   **FORCED, not GUARANTEED — and the suppression must not swallow the repair.** `SUB_STATE` is
   never buffered for replay, so a greeting written to a socket that then dies is simply gone; the
   local `attached()` check cannot see that. The suppression memory would then hold the value the
   client never received and silence the resume re-assert that exists to repair it. So **a resume
   FORCES the first data-state re-assert** — `SUB_STATE` only; `TABLE_STATUS` keeps no such memory.
   Forced, and not CLEARED: clearing the memory asserts the client holds nothing, which is as false
   as holding a value it never received, and on the legacy path — where the projection can withhold
   the frame — a cleared memory then suppresses the next real transition as though it were a no-op.
   Forcing writes the memory only when something actually goes out, so every resume attempt repairs
   and none consumes the repair. It costs one frame per subscription per resume and it is the only thing standing
   between an unretained signal and a permanently wrong client.

   The forced greeting applies to a fresh SUBSCRIBE and to a re-SUBSCRIBE on a live sub id, and it
   needs an explicit FORCE — clearing `lastSubState` is not enough, because the default-valued frame
   would then match the default and be suppressed by the very rule the greeting is overriding. It
   does NOT apply to the activation re-assert, which keeps the suppression that makes it silent when
   nothing moved.

   **The greeting follows the echo on one thread, in order — which is all that is claimed.** An
   earlier draft said they shared a lock. They do not: the echo goes out before the binding block and
   the greeting inside it. The same thread writes both while handling one SUBSCRIBE, so a client sees
   them back-to-back, which is enough for a state machine that resolves on frames rather than timers.

   **Rejected: putting the bit on the SUBSCRIBED echo.** Tempting — the echo already carries
   `total_rows` and the two would arrive atomically. It makes TWO carriers of one fact, computed in
   two places and free to drift, which is the defect shape this issue has paid for more than any
   other. The window it closes is one frame on one socket, and the client's own machine closes it.

   **The client half, because this cannot be half-shipped** — 4c learned that twice. The trap is the
   local default: `onState` replays the current value to every new subscriber, immediately, before
   any server frame. A record view that "resolves on the first data state" would resolve on a value
   the server never sent. **So the data state is a DISCRIMINATED value inside `SubscriptionState` —
   `{kind: 'unknown'} | {kind: 'known', incomplete, pending}` — and not a side "have I seen a frame"
   bit**, which is easier to forget and recreates the bug. Only a received `SUB_STATE` produces
   `known`. Health keeps its own default, which was always a fact about a table rather than about
   this subscription's rows.

   The record view's machine: start LOADING; a REJECT is refused; any row makes it found, and a later
   state never demotes a non-empty view; a re-subscribe returns to LOADING and UNKNOWN. **Zero rows
   is `not-found` only on `known && !pending && !incomplete`** — all three, because a TRUNCATED
   prefix that happens to be empty is not a final answer either, and `incomplete` is the field that
   says so. Anything else with zero rows stays LOADING. A scope that never reads
   (#194) stays LOADING, which is correct and is explained by `TABLE_STATUS`, not resolved by
   guessing. The acceptance criterion is that a record view on a cold scope shows loading and then
   the row — never "no longer available" and then the row.

   **Protocol: 1.21**, additive, bumped in both languages with a shared codec vector. §5c-ii's
   closing note that "the frame's bytes do not change" and that the four send callers move unchanged
   is superseded here: the frame widens, the greeting is forced, and the emit paths gain a gate.

   **3b-ii — release grace**, deferred to its own slice because it is a different machine. A released
   scope lingers for a configured grace before the demand set stops publishing it, so navigating away
   and back does not tear a source down and re-open it. It belongs to the single writer of demand and
   means *keep publishing the scope until the grace expires*, so the adapter's eviction fires once,
   late; putting the grace at the adapter instead would desynchronise a source's lifetime from its
   cache eviction, which is the one thing slice 2 spent its review getting to line up. What it needs,
   recorded so the slice starts from it rather than discovering it: expiry per PHYSICAL scope rather
   than per session; active-versus-grace held separately, so a re-subscribe inside the grace cancels
   rather than races it; a generation on each timer so a stale one cannot retract a scope that has
   since been re-demanded; and a defined answer for a metadata activation, a coordinator close and a
   worker death during a grace. Its interaction with `pending` is to be tested rather than asserted:
   a re-subscribe inside the grace finds the scope materialised ONLY if demand never actually dropped
   and a read had already landed — a scope released and re-opened, or one whose runtime closed, is a
   FIRST open again and reports pending.

   *3b-ii — PARKED after three gate rounds, design recorded.* Not implemented, and the ADR above
   still describes the behaviour that ships. It is parked on a judgement about value rather than a
   defeat: each round removed a mechanism the slice had invented and no component here can execute —
   a payload cap enforced where the payload is invisible, an eviction policy against limits that
   were never built (only a per-SESSION count exists, and a graced scope can never occupy a slot
   under it), and a restart interception on a wire that does not carry graced-ness. What survives is
   below and is small; what it is worth is a saved teardown-and-re-open on navigation, in process,
   for pull sources.
   
   **Resume it with #205**, which is where the payload limits §3 promises actually get built and
   where the demand value starts carrying scopes across a broker — the two facts this slice kept
   having to assume. The design below is what three rounds converged on; the open decisions it still
   needs are the release-class carrier through the session's four call sites, and confirmation that
   the trim rule above is the one #205 wants.

   *The design as it stood.* The grace is a bet: that a user who navigated away
   from a directory is coming back, and that tearing the source down and re-opening it in between
   costs more than holding it. It lives with the single writer of demand and means *keep publishing
   the scope until the grace expires*, so the adapter's eviction fires once, late.

   Each round removed a mechanism rather than adding one, and the third removed the most: the slice
   had grown a payload cap, an eviction policy and a restart interception, none of which any
   component here can execute. What is left is small enough to be checked by reading it.

   **THE GRACE IS BOUNDED BY ITS OWN SIZE, because the caps §3 promises do not exist.** §3 names five
   limits; one is built — a per-SESSION scope count, evaluated at SUBSCRIBE on the scopes a session
   HOLDS, before translation. A graced scope belongs to no session and is post-translation, so it
   cannot occupy a slot under that cap and evicting graces could never free one: the eviction rule
   the previous draft carried was unenforceable against the only limit in the tree. So the bound is
   direct — **the grace map has a maximum entry count, and a departure that does not fit is released
   immediately**, failing to the non-speculative side. The subscribe-time cap is untouched and keeps
   measuring exactly what it measures today.

   When the payload limits §3 promises are built — #205, where the demand value actually crosses a
   broker — the rule they inherit is already decided: **the publish path trims graces,
   earliest-deadline-first, until the payload fits, and only then may a subscribe be refused.** A bet
   nobody is waiting on must never cost a user a subscription they are. Stated here so that slice
   does not have to rediscover it; not implemented here, because there is nothing yet to trim against.

   §3's bound and its limits paragraph are amended in place to say so, rather than left to contradict
   this slice.

   **The remembered set is the last ADOPTED ACTIVE demand — never the payload.** Confusing them is
   fatal in a way that looks self-consistent: a graced scope IS in the payload, so remembering the
   payload would make the scope's own expiry read as a fresh departure and re-grace it forever.

   **A grace may only hold what was actually published**, because churn is lingered 150ms: a scope
   that appears and disappears inside that window was never published, and gracing it would open a
   source for a directory nobody is looking at — manufacturing work rather than deferring its end.

   **"Successfully" means the publish call RETURNED NORMALLY.** On a throw nothing advances, nothing
   is graced and nothing is purged. The purge happens only after a publish returns, because the
   grace's final retraction is a ONE-SHOT timer: purge-then-publish-then-throw would empty the map
   with nothing left to re-arm, and the adapter would keep a set that still names the scope. The
   residual is stated rather than implied: on an asynchronous transport a message can be accepted and
   dropped afterwards, so the no-manufactured-demand property holds per call, not end to end.

   **EVERY RULE BELOW IS A PROPERTY OF THE PUBLISH PATH**, which is already the one critical section.
   That is the whole locking story, and it replaces a previous draft's "one monitor over everything",
   which would have put a transport publish underneath a session lock — a session drops a
   subscription while holding one. Contribution writers keep their lock-free writes; a write that
   races a publish only delays its effect and the writer's own `schedule()` re-arms.

   - **Cancel:** a scope present in the freshly computed ACTIVE set is removed from the grace map by
     the publish path, before the expiry purge runs. Nothing outside that path ever touches the map —
     the previous draft said a re-subscribe removes its entry "on the way in", which is the session
     thread, which is the rule it had just abolished.
   - **Purge:** `deadline <= now` on a MONOTONIC clock, so a wall-clock step neither releases every
     graced scope at once nor holds them for the size of the step. The test seam is an injectable
     time supplier beside the existing scheduler.
   - **Activation:** a publish that observes a contribution instance DIFFERENT from the one it last
     published empties the grace map and adopts its computed active set as remembered, gracing
     nothing. Keyed to what the publish can see rather than to an event on another thread — the
     previous draft cleared in the contribution setter and diffed in the publish, so a lingered
     publish arriving first would grace exactly what the activation removed, including the physical
     scopes behind a virtual table it had just stopped serving. It is a conservative trade: a no-op
     republish discards bets that were still good, and one re-open is what a bet was worth.
   - **Arm:** every publish, having recomputed the map, arms the expiry future at the earliest
     remaining deadline, cancelling any later-armed one and clearing it when the map is empty. The
     expiry future is SEPARATE from the linger future and never consumes its latch — sharing them
     would make a grace timer swallow the next subscribe's linger and delay a scope being ADDED,
     which is the one thing this slice must never do.

   **NOT EVERY RELEASE IS A NAVIGATION, and the coordinator cannot tell.** Both a closed tab and a
   scroll arrive as one zero-argument callback, deliberately. So the release CLASS is passed in:

   - **graced** — a navigation, and a schema-change invalidation, where the client is told to
     re-subscribe and usually does. That is the bet working;
   - **not graced** — a session END, whose scopes already survive the full session retention window,
     so a grace on top buys nothing because the bet cannot pay off; and an ENTITLEMENT REVOCATION,
     where the client cannot re-subscribe at all, so the framework would be reading on behalf of a
     principal it just de-entitled. No rows leak — the subscription is gone — but a revocation that
     keeps a source read alive is not a sentence this ADR should have to defend.

   A session end removes its entry in the same call, so the departing scopes are captured from the
   removal, translated with the contribution current at that moment, and marked ungraceable; the
   publish path consumes only the entries it actually observes departing in that publish's diff and
   carries the rest forward. A contribution change clears everything anyway.

   **A RESTART MAY RE-OPEN A GRACED SCOPE, and this slice does not prevent it.** A previous draft
   said a graced scope not currently materialised is dropped rather than re-opened; neither side can
   decide that. Graced-ness never reaches the adapter — the demand set is a flat set of scopes — and
   a restart re-seeds from the demand view and opens everything in it synchronously, before the
   coordinator could intervene. Carrying graced-ness on the wire is a shape change #205 would have
   to take across Kafka, which is not this slice's to spend. So the residual is stated: a restart may
   materialise a graced scope for the remainder of its grace, the cost is one read nobody looks at,
   and 3b-i is unaffected because such a scope truthfully reports `pending`.

   **CLOSE.** `close()` becomes synchronized, so it cannot interleave with a publish: it latches
   closed, cancels BOTH futures, empties the grace map and publishes nothing further. No final
   retraction is owed — the publisher's own close tombstones the whole server's demand — and an
   arming attempt that loses the race to `shutdownNow()` swallows the rejection when closed, exactly
   as the linger already does.

   **Where the grace applies at all.** Only when the publisher carries scopes. The SPI default
   collapses a scope set to bare table ids and Kafka does not override it, so under that publisher a
   release grace would silently become a TABLE-level grace; it holds in process today only because
   the monolith wires the in-process transport, which is an accident of wiring rather than a rule.
   #205 owns re-deciding it, and must, because it is the prerequisite for everything else there.

   **Configured**, as slice 4d's manual-refresh floor is and for the same reason — a property of how
   people navigate, not of a source's cadence. `webui.limits.release-grace-ms`, default a few
   seconds, **0 disables** and restores today's behaviour exactly; and
   `webui.limits.release-grace-scopes` bounds the map. One counter for graces armed, expired and
   refused-for-space, because §3 already calls these limits "new operational surface with numbers an
   operator has to choose" and nobody can tune blind.

   **The tests, and the seams they need.** `currentDemand()` is documented as "the set that would be
   published right now" and stops being that: it is renamed to the ACTIVE set, existing coordinator
   tests keep asserting on it and construct the coordinator with grace 0, and the grace is asserted
   on the recording publisher's PAYLOAD with a delay-honouring scheduler — the existing inline seam
   discards delays, and with a non-zero grace a publish that arms an expiry would re-enter itself.
   Five cases, each failing if its rule is removed: a released scope is published before its deadline
   and gone after; a scope subscribed and unsubscribed inside the linger is never published; a
   session end is not graced; a full grace map releases immediately; and a re-subscribe INSIDE the
   grace finds the scope still materialised, which is where the grace and 3b-i could silently
   disagree. Testing items 4 and 17 run with the grace at 0.

4. **Pull sources.** Two landings, for the reason the signals cannot be half-shipped (§4).

   **4a — the driver.** `Capability.SNAPSHOT`, the framework-side re-materialise-and-diff with §4's
   four rules, and two of the triggers: a param change (a new scope is already a new materialisation)
   and a declared cadence (`refreshMs`). Server-side only; no protocol change.

   **Snapshot mode is a property of the TABLE, not of the plugin.** `SystemInfoPlugin` is the case
   that settles it: `processes` and the history tables push, while `threads` polls — one plugin, both
   modes. A plugin-level flag could not express that, and inferring pull-ness from "implements
   `snapshot`" would silently re-route every existing source, because `snapshot` has always been a
   SUBSCRIBE adjunct that plugins implement for the snapshot service. So a table declares its mode,
   the default stays `subscribe`, and a snapshot-mode table requires a plugin that declares
   `SNAPSHOT`.

   **The caller is `threads`, converted.** It hand-rolls a timer, an `emitted` map and its own
   patch/delete diff — precisely the duplication this section argues the framework should absorb — so
   the conversion proves the claim by DELETING that code rather than by adding an example beside it.
   Its `refreshMs` matches the sampler's existing interval, so the table refreshes exactly as often as
   it did; a slower default would be a behaviour change smuggled in under a refactor.

   **Not over Kafka yet.** The Kafka snapshot path drops the request's params when it invokes the
   provider, so a parameterised pull table is a monolith capability until #205 carries scopes
   across the transport. Stated here because the alternative is someone deploying it and finding out.

   **4b — wire the status path that already exists.** Before any new signal: **nothing on the server
   ever sends `TABLE_STATUS` to a client.** It is registered in the codec, the client decodes and
   routes it, doc 08 documents it, a client test exercises it against synthetic frames — and the
   adapter's `TableStatus` reaches `SourceTableFeed`, which logs it and stops. `LIVE | STALE | ERROR`
   is a half-built path that predates this ADR, so adding a value to it would be adding a value to a
   signal nobody emits. 4b wires the sender: adapter status → the feed → the sessions holding
   subscriptions on that table → a per-subscription `TABLE_STATUS` frame → the staleness UX doc 08
   already promises.

   Four rules fell out of building it, all of them because health is a fact about *now* rather than an
   event in a stream:

   - **Read at send time, never carried.** Fan-out runs on a pool, so two transitions can be delivered
     out of order — and a client left holding the older one has no way to find out. The session reads
     the current status when it sends, which makes delivery order irrelevant. "At send time" means
     inside the same critical section as the write, not merely in the same method: a value read a few
     lines above the lock is a value two tasks can capture in one order and write in the other.
   - **A new subscription is greeted.** A source already `ERROR` before anyone subscribed emits no
     further transition, so a transitions-only path leaves that client believing `LIVE` forever.
   - **It is never RETAINED, and a resume re-asserts it.** The frame is sent only while a socket is
     bound at the moment of the write, and leaves no resume-buffer entry: replaying one would deliver
     a claim that was true when it was made and has since expired. Checking attachment before sending
     only narrows that — the socket can go away between the check and the write — so the check lives
     under the send lock, and a frame that is not sent consumes nothing at all. (One that IS sent
     consumes a seq and can still be lost to a socket dying mid-write; that costs a hole in the
     sequence, which the client tolerates because it tracks a high-water mark rather than contiguity,
     and nothing stale is left behind to replay.) Nothing is lost,
     because after the replay the session re-sends the current health for every table it still
     subscribes, which is a better answer than a buffered frame could be.
   - **The `detail` does not travel.** It is operator-facing text written by plugin code — JDBC URLs,
     exception messages, hosts, paths — and this frame goes to every entitled client. The state is
     what a panel renders; the reason stays in the log.

   And one about volume: a source reports health on its own cadence, not on transitions, so a repeat
   of the state a client already holds is stored and not sent. One fan-out is
   `sessions x subscriptions` frames, which is the whole cost of a flapping source. Storing and
   deciding are ONE atomic step, because as two they let concurrent reports interleave so that each
   sees the other's value as the previous one and neither publishes — a transition lost rather than
   coalesced, with nothing left to correct it.

   A session has one ordering rule between its locks — the binding lock before the send lock — and it
   is checked rather than documented. Getting it backwards is a deadlock, which is the one failure
   that leaves nothing to read: no exception, no log line, a session that stops. The fix for the
   routing race introduced exactly that inversion, and a check that throws where the order is broken
   is the only reason it did not survive the round.

   **4c — the subscription's own data state, and the staleness UX nobody ever wired.** `refreshing`
   and `incomplete` as a SUBSCRIPTION state rather than a health value (§4 explains why the two have
   different shapes) — **plus the client half of 4b**. 4b found the server had never sent
   `TABLE_STATUS`; the matching hole on the client is that **no view consumes it**. The worker decodes
   the frame and `Subscription.onStatus` exposes it, and the only callers in the tree are a telemetry
   sink, the dev-harness `main.ts`, and test stubs. Doc 08 has promised "drives panel staleness UX"
   for as long as both halves have been missing. Adding a second signal that nothing renders, next to
   a first signal that nothing renders, would be building the same gap twice.

   **A new frame, not a wider `TableStatus`.** `SUB_STATE` (S→C, rides `sub_id`) carries
   `{incomplete}`. Health is a fact about a TABLE that every subscription to it shares; data state is
   a fact about the rows THIS subscription holds. They are produced by different parties — the bus
   feed versus the pull driver's materialisation — and merging them into one message means whichever
   party sends must also assert the other's value. Widening `TableStatus` costs no bytes and one
   round of confusion per reader forever.

   **`refreshing` was built and then taken out.** It was specified here as the other half of the
   signal, implemented end to end, and removed after one look at it running: on a table with a
   cadence the badge appears and disappears every tick, and chrome that comes and goes in a toolbar
   reflows the grid under the pointer. What is left is the state that HOLDS between refreshes, which
   is the only kind a panel can usefully render. Once nothing rendered it, nothing carries it — the
   field, the transient/persistent split, the clear-on-disconnect rule, the counted in-flight
   refreshes and the "shorter than a fan-out tick is invisible" reasoning all went with it. An
   unconsumed signal is the defect this slice exists to clear up, not one to add.

   **Scope-derived, subscription-addressed.** The state lives on the scope's materialisation (slice
   4a) — which is what a refresh acts on, and what truncation is a property of — and is DELIVERED per
   subscription because that is the address a client can route. Two subscriptions on one scope
   therefore always carry the same values; a per-subscription flag would be a second source of truth
   for a fact that has one.

   **All five of 4b's rules carry over**, because `incomplete` is the same shape of thing: a fact
   about now that a client holds until told otherwise. Read inside the same critical section as the
   write, greet a new subscription, re-assert after a resume, do not re-send a state the client
   already holds, and never retain one for replay.

   With one addition that follows from there being a default: **"never told" IS the default**, so a
   scope that is whole sends nothing at all rather than a frame saying nothing is wrong. A truncation
   that clears still sends — the client is holding `incomplete` and only a frame can take it back.

   The materialisation WAKES the fan-out when the value moves; the payload is read at send time. The
   wake carries the scope and never the value, for the reason 4b arrived at the hard way: a value
   carried through a pool can be delivered out of order, and the client left holding the older of two
   states has nothing to correct it.

   **One state object reaches a view, not two callbacks.** This is the finding that decides whether
   4c repeats 4b: `Subscription.onStatus` exists, is decoded, and is consumed by nothing — and adding
   `onDataState` beside it is the same mistake with a second name. The connection layer merges health
   and data state into ONE current-value object per subscription (`{health, incomplete}`),
   replayed to whoever subscribes to it — a view that mounts after the frames arrived still gets the
   current values, which is exactly the property a per-frame callback lacks. The two wire frames stay
   separate because they are produced by different parties; the client is where they become one fact,
   because the client is where they are rendered together. The unused `onStatus` callback goes.

   **Acceptance is a rendered view, not a decoded frame.** The slice is not done when the state
   arrives; it is done when a real view's toolbar shows it, asserted by a test that fails if the
   rendering is removed. Everything else in this slice has been built before, twice, without that.

   **Monolith-only, like 4a.** The materialisation runs in the adapter tier, so in a distributed
   deployment this state has to cross the bus — and §4 rejected scoped status records over Kafka.
   #205 owns that; until then a pull table is a single-process capability and this signal is too.
   Stated because the alternative is someone deploying it and finding out.

   **Where it renders is per VIEW, not per panel.** A panel can hold two views on two tables, so a
   panel-level badge is a claim about whichever one the shell happened to ask. The indicator belongs
   to the view's own toolbar — which, for a one-view panel, folds into the header anyway (#158), so
   the common case looks panel-level without lying about the uncommon one.

   **4d — the user's refresh.** `chrome.refresh` as a framework action on the VIEW, not the panel —
   the same targeting 4c's indicator uses, and for the same reason: a panel can hold two views on two
   tables, and a panel-level refresh is a claim about whichever one the shell happened to ask. A
   one-view panel folds its view toolbar into its header (#158), so the common case still reads as a
   panel-header button without lying about the uncommon one. (A panel-scoped "refresh everything
   here" remains possible later as a separate control that invokes each view's; it is not this, and
   defining it as this is what leaves the multi-view case undefined.)

   **The action is the affordance; the refresh is a SUBSCRIPTION VERB.** `REFRESH` (C→S, on `sub_id`,
   correlated) and `REFRESHED` (S→C, an outcome) — SWP 1.20. This is not a new action-dispatch
   mechanism and not "the first server-backed framework action": it is addressed the way `VIEWPORT`,
   `SUBSCRIBE_UPDATE` and `LOCATE` are, each being a thing a client asks of one live subscription and
   reaches from a different piece of UI. §4's trigger 2 said "not a new frame" and is corrected above
   — it was defending against a second dispatch mechanism, which still holds, and overreached into
   the wire.

   **But the analogy is about ADDRESSING, not about whose data moves, and the split is the design.**
   `VIEWPORT` changes what one subscription SHOWS; `REFRESH` asks a SHARED source to do work, and the
   rows it brings back reach every subscription on that scope. So:

   - **Sub-addressed**: the authority to ask (the subscription was accepted for this scope, for this
     principal), the tenure that says the asker is still there, the correlation, and the reply. A
     reply belongs to one asker because only one asked.
   - **Scope-addressed**: the materialisation itself, the coalescing, the rate floor, and the effect.
     Two views on one directory share one read, one floor, and one set of resulting deltas.

   Reading it as sub-addressed all the way down would give each subscription its own read of the same
   directory, its own floor, and no answer to "who else is this costing".

   It routes by live subscription id: the view exposes a `refresh()` (the shell never learns a
   `sub_id` — a view already holds its own subscription, and handing ids up to the shell invents a
   second place that can get them wrong), and the server resolves `(table, scope)` from its own
   accepted-subscription map — never from client-supplied params, which would let a caller refresh a
   scope it never opened.

   **A sub id is not a durable address, so the request carries a TENURE.** The reply is asynchronous,
   and a sub id can be dropped and re-SUBSCRIBEd to something else in between — 4b found the same
   thing about status fan-out and fixed it with a lock; here the window is a whole source read, which
   no lock can span. The session stamps the tenure of the subscription it accepted the request for,
   and on completion a moved tenure means the answer is dropped: no flush, no reply, nothing sent to
   whoever holds that id now. The client clears its own pending state on a re-subscribe, so nothing
   is left waiting.

   **The button stops on the ANSWER, and the answer means one thing.** `REFRESHED` says: a read
   completed and its diff was applied, and this subscription's pending deltas were flushed before
   this frame went out. It does NOT say the rows on screen changed — a refresh that finds nothing new
   emits no delta at all — and it cannot say anything about paint. That is why the pending state ends
   on the reply rather than on a visible change: the reply is the only event that exists in every
   case.

   **"Refresh now" means a read that STARTED after the click**, which makes the queue a state machine
   rather than a wish. Per scope there is at most one read RUNNING and at most one QUEUED:

   - A click while nothing is running starts a read.
   - A click while a read is RUNNING — cadence tick or manual — cannot join it: that read may have
     reached the source before the click, and answering from it is a button that lies about what it
     did. It queues. (In practice a second click during a running MANUAL read is refused by the floor
     first; this is the path for a cadence tick, or a source slower than the floor.)
   - A click while a read is queued-but-not-started JOINS it. That read has not touched the source
     yet, so it will start after this click too, which is the whole of what the caller asked for.

   Every waiter on a read gets that read's outcome, and a read whose result is discarded as
   superseded (slice 4a's fence) answers nobody — a waiter is only ever told `APPLIED` about a read
   whose diff actually landed. That guarantee stays in the server: the frame does NOT carry a
   generation, because no client can do anything with one, and this ADR has already deleted two
   fields that travelled to no reader.

   **The floor is checked at REQUEST time, before any join or queue**, and measured from when the
   last manual read for that scope STARTED. That ordering is what keeps the two rules from
   contradicting each other: a second click during a running MANUAL read is inside the floor, so it
   is refused immediately rather than queued behind it — a button left pending because it is waiting
   out a rate limit is the pending-with-no-answer failure this design is shaped around. The queue is
   therefore for the case the floor cannot answer: a read is running that PREDATES the click (a
   cadence tick, or a manual read on a source slower than the floor). Measuring from the start rather
   than the finish also means a slow source does not extend its own refusal window.

   So the order of checks on a request is: is this subscription still yours and refreshable → the
   session's token bucket → the scope floor → then join, queue, or start. A queued read never waits
   for the floor again; it passed on the way in.

   **A queued read is dropped when what it was for is gone**, and each of these has a definite
   answer: the scope is released (every waiter gets `CANCELLED`), the source restarts or closes
   (`CANCELLED`), or the last waiter's subscription tenure moves (nobody is asking any more — drop
   it, send nothing). Tenure is per WAITER, not per read: one waiter re-subscribing drops only that
   waiter's reply, and the read continues for the others. A read already RUNNING is never cancelled —
   it is a plugin call in flight, and 4a's rule is that its result either applies or is fenced.

   **A manual refresh does not reset the cadence.** The next tick comes when it was always going to;
   a refresh that reschedules the timer lets a user with a mouse change a table's poll rate.

   **The limit protects the SOURCE, not just the session.** Per-session limiting is necessary and not
   sufficient: fifty sessions on one expensive scope each spend their own budget against one source.
   So there are two — a per-session `SUBSCRIBE`-style token bucket, and a per-SCOPE minimum interval
   between manual reads.

   **The scope floor is a plain configured minimum, and is NOT derived from `refreshMs`.** Deriving
   it was wrong in both directions: a one-shot or manual-only table (`refreshMs` absent or `0`) would
   get a floor of zero, and those are exactly the tables with nothing but the button pointed at their
   source; while a table on a one-minute cadence would refuse a manual read for a minute, which is
   precisely when a user most wants one. The floor exists to stop button-mashing, not to ration
   refreshes, so it is short (order of a second) and the same for every table until an operator says
   otherwise. A caller inside it is refused with `RATE_LIMITED` rather than silently coalesced,
   because a refusal is information and a silent no-op is a button that appears broken.

   **Every outcome is terminal**, because a pending button with no answer is the failure this design
   is shaped around: `APPLIED`, `RATE_LIMITED`, `NOT_REFRESHABLE` (a push table, or a virtual table —
   see below), `UNKNOWN_SUBSCRIPTION`, `SOURCE_FAILED` (the snapshot threw; the previous rows stay,
   which is 4a's rule, and the user is told rather than left watching a spinner), and `CANCELLED`
   (the source closed or the session is going away).

   **Plus one the design did not foresee and the implementation did: `NOT_READY`.** A scope's
   materialisation opens a demand-linger after its subscription is accepted, so a user who presses
   Refresh in the first moments of a panel is asking about a scope that has no materialisation yet.
   Answering `NOT_REFRESHABLE` there says something false about the TABLE when the truth is about the
   timing — the data they asked for is already on its way. The distinction is cheap and the
   alternative is a control that lies during the one second a user is most likely to press it.

   **A cadence tick SKIPS while a read is running; a manual ask queues.** Both follow from "at most
   one read per scope", and the asymmetry is the point: a tick's purpose is freshness, a read is
   already fetching it, and the next tick comes anyway — while an ask has someone waiting on an
   answer and cannot be dropped.

   **`REFRESHED` is not retained for replay.** Same reasoning as 4b's status and 4c's state: an
   answer to a question asked over a socket that no longer exists is not worth delivering, and a
   replayed one would resolve a pending button in a view that has since re-subscribed. The client
   clears pending on disconnect, on a gap, and on a re-subscribe — the button is local state about a
   request, and a request does not survive its connection.

   **A refused refresh is audited.** Rate-limited and unknown-subscription refusals are what an
   operator goes looking for after a source falls over, and they are invisible in the data plane.
   Audited on the OUTCOME through the existing action-audit path (ADR-0023, and #109's lesson:
   auditing the dispatch records intentions, not events).

   There is no `UNAUTHORIZED` outcome, deliberately: **authority rides the subscription**. It was
   checked when the subscription was accepted, and a role downgrade DROPS the forbidden subscriptions
   (#100) — so a caller who has lost entitlement is asking about a sub id that no longer exists and
   gets `UNKNOWN_SUBSCRIPTION`. A second entitlement check here would be a second place for the two
   to disagree.

   **Offered only where it does something, and refused there anyway.** `view.refreshable` is one
   derived boolean with one definition: the view is bound to a SOURCE table whose `mode` is pull.
   Everything else is false — a push source table, and a virtual table over one (deferred below) —
   and false means the button is ABSENT rather than rendered-and-refused, which is the same rule
   #119's guard follows.

   The client needs the table's `mode` (1.16) for it. The definition already carries it; the client
   interpreter simply never read it, so this is a `TableModel` field and a context value the action's
   `visibleWhen` reads — NOT a new metadata version. It derives from the LIVE model and repaints
   through the same chrome re-render set the view caption uses (#131), so a table that changes mode
   under an open panel updates its toolbar rather than keeping a button that has stopped meaning
   anything.

   And the server refuses a refresh it should not serve regardless of what any client rendered: a
   `visibleWhen` guard is an affordance, not a permission.

   **Deferred, explicitly.** A virtual table over a pull source is refused (`NOT_REFRESHABLE`) rather
   than silently doing nothing: the request would have to reach its physical inputs, which is slice
   5's `paramMap` territory. And like 4a and 4c this is monolith-only — the host is in-process, and
   the request would otherwise have to cross the bus (#205).

   Split from 4c because the signal is useful without the button — a cadence refresh is the trigger
   most subscriptions will ever see — and because the button is a protocol change, an action
   declaration, a client seam, two rate limits and an audit, none of which the signal needs.
5. **Virtual tables: a scope travels through.** §5's `paramMap`, its reconcile checks, and the rule
   that a scoped aggregate's `groupBy` includes its input's param columns. Its own slice because §5
   described it and no slice owned it — the gap that let slice 3 defer virtual tables without anywhere
   to defer them *to*. Until this lands, slice 3's reconcile error is what stands in its place.

   **ONE instance serves every demanded scope**, as a scoped source table already does. A virtual
   table taps its inputs' materialised tables, and those hold the rows of every demanded scope in one
   keyed store; the pipeline runs once, its output carries the param columns, and each subscription's
   existing scope predicate narrows it. The alternative — an instance per scope — duplicates a
   pipeline per user, needs a home for each output, and invents a second lifecycle beside the one
   demand already drives.

   **Which makes the key invariant the whole of this slice, and §5 states only half of it.** §5 says
   a scoped aggregate's `groupBy` must include the input's param columns, because a `count` grouped
   by nothing yields one constant-keyed row per scope and those rows collide. A **project** that drops
   a param column is the same defect earlier: the subscription predicate downstream has nothing left
   to filter on. So the rule generalises — **a scope's param columns survive every stage, and stay in
   the key** — which is §3's invariant applied transitively, checked per stage at reconcile.

   **The left of a join is the PIPELINE SO FAR, and what the pipeline carries is a COLUMN per param.**
  That sentence took FOUR readings, each looking right until the shape that exposed it:

  1. the head's scalar `input` — a `union` head has none, so the rule vanished after one;
  2. the head's inputs — misses the scope a PREVIOUS join brought in, and only shows with an
     UNSCOPED head, because while the head is scoped it carries the param column and the rule fires
     anyway. `filter(dirs) → join(files) → join(tags)` compared `tags` against a table with no
     params, found nothing to cross, and let a `tags` row from another folder attach on a shared
     name;
  3. the accumulated set of input TABLES — but a join TRANSLATES. After `on: {dir: folder}` the
     column carrying the param is the left's `dir`, so asking a later join to equate `folder`
     refuses a correct document: a spurious refusal, which is as bad as a check that never fires;
  4. a map from param to the column currently carrying it, updated as the pipeline goes. A param the
     left already has keeps its column (an equated pair collapses to the left's); a param the left
     does not have is unconstrained at that join, and enters the pipeline under the left column its
     `on` equates — or, if `on` does not, under the name `select` exposes it as, which only becomes
     a scope column once an `aggregate` groups by it.

  The fourth is the one the ADR meant by "the same logical param after translation". The first three
  all pass every fixture whose head is scoped, which is why each survived a round of review.

  **A SELF-JOIN is not exempt**, though "the same table at the same scope on both sides" sounds like
  it should be — and that reading shipped for one round. The map gives both sides the same DEMAND;
  it does not give them the same rows. They are independent taps of one store holding every scope
  anyone demanded, and the per-subscription predicate narrows at the very end on the LEFT's columns,
  so a self-join on `name` alone attaches an arbitrary other directory's row and the predicate then
  passes it. **Demand is not membership** — the distinction this whole section exists to maintain,
  lost inside a fix for it.

  **But survival is not enough for a JOIN, and a join is §5's own example.** `JoinOperator` indexes
   the right side by the declared `on` value alone, so carrying scope columns in the key still lets a
   left row from one scope enrich from a right row in another: no error, just wrong data, for a user
   who asked for neither. `on` is already a LIST of column pairs, so the rule is expressible without
   touching the operator.

   The rule is over the **same logical param after translation**, not over same-named columns:
   **for each of this table's params that `paramMap` feeds into BOTH sides, `on` must equate the
   column carrying it on the left with the column carrying it on the right.** Stated as "every param
   column both sides carry" it would be wrong twice — forcing a left scoped by `tenant_id` and a
   right scoped by `dir` to equate two unrelated columns, and missing one param that reaches the two
   sides under different names, which is the case `paramMap` exists for. A side that carries no scope
   is a lookup table and may enrich every scope, which is the point of joining it; a side scoped by a
   param the other side never sees is likewise unconstrained by this rule, because there is nothing
   to cross.

   **`paramMap` is per input, maps by NAME, and its values are typed**: `{"<input>": {"<input's
   param>": {"ref": "<this table's param>"}}}`, or `{"literal": "/etc"}` where a pipeline pins one
   side. A bare `$name` string was the first draft and is not used: literals are permitted, so a
   value beginning with `$` would be ambiguous exactly where being wrong is silent.

   **A literal-pinned input is filtered AT THE TAP.** Demand asks for the literal's scope, but the
   input's store also holds whatever scopes other subscriptions demanded — so without a stage-local
   predicate the pipeline would consume rows from a scope this table was never pinned to.

   **A param's declared column must be the one the pipeline CARRIES it in**, which is a different
   claim from "that column is emitted and keyed" and does not follow from it. Any key column
   satisfies the weaker one — so `param folder → column name` over an input scoped by `dir` sends the
   demand out on `dir` while the subscription predicate narrows on `name`, two unrelated columns, and
   an aggregate grouped by `name` folds two directories into one row. That is the failure this
   section names first, and the reason it needs no separate aggregate rule is precisely that THIS
   rule holds. It was written here and, for one round, implemented as the weaker one. A param that
   reaches no input at all is refused for the same reason: a param says which data EXISTS, so one no
   `paramMap` carries demands nothing and only filters a column.

   A `ref`-mapped input needs no such filter — but **only because the key rule above holds**, and the
   two have to be read together. Every demanded scope flows through carrying its columns, and the
   per-subscription predicate narrows at the end; between them sits any aggregate, which collapses
   whatever it sees. If its `groupBy` did not keep the ref-mapped param columns it would fold one
   user's directory into another's total before any predicate could separate them, and the answer
   would be wrong rather than merely unfiltered. The no-filter claim is therefore a consequence of
   the invariant, not an independent one.

   **A mapping may not WEAKEN provenance, at EVERY boundary it crosses.** §6's whole mechanism is
   that a `principal` param's value comes from the session and a client-supplied one is refused — and
   translated demand does not pass back through the source-side resolver, so a virtual `client` param
   mapped into an input's `principal` param would hand a caller the entitlement §6 exists to protect.
   Reconcile therefore allows `principal` ← `principal` only. A `client` param accepts `client`, a
   literal, or a `principal` — that last one only NARROWS (a session value landing in a slot a caller
   could have typed), and refusing it would make a table harder to lock down than to leave open. An
   input param declared `literal` is fixed by its own declaration and may not be mapped at all — a
   standing rule, independent of #187.

   **An UNMAPPED literal input param stays refused too, which #187 did not change.** The reason moved
   rather than disappearing: a literal is filled from its declaration by the SUBSCRIBE path, and
   `VirtualScopes.Compiled.inputScopes` builds each input's scope from the `paramMap` alone — it never
   consults the input table's own declarations, because translated demand does not pass back through
   the resolver. So a pipeline still cannot read a table whose literal param it does not supply, and
   teaching `inputScopes` those declarations is separate work. What #187 *does* relax is the **own**
   side: a virtual table's own `literal` param that carries a value is `alwaysPresent`, so it may
   supply a `ref`. That helper asks a runtime-presence question, so it keys on the value's presence
   and not on the provenance — a literal from a pre-1.21 document has none.

   **A literal must also satisfy the target param's own `values`/`pattern`.** Those exist so the
   source never sees anything else, and the resolver enforces them on every client-supplied value; a
   `paramMap` literal is a second path to the same param, and a compile-time constant, so checking
   it here costs nothing and skipping it hands the source a scope its own declaration forbids. The
   `ref` form is the same question one level out — a virtual param with no constraint feeding a
   constrained input param WIDENS it — and that one is 5b's, at the boundary where the translated
   value is built, because it is not decidable from the declarations alone.

   The check is applied at **each** virtual boundary, not only where a physical source is reached: a
   table mapping its own `client` param into an intermediate virtual table's `principal` param is
   rejected there, before that intermediate composes anything onward. Checking only at the bottom
   would let a chain launder provenance one hop at a time, which is the same defect with more steps.

   **A virtual table's params are declared the way a source table's are** — each names a `column`
   that must be in the table's OUTPUT schema and in its key (§3, unchanged, now applied one level up),
   which is what the subscription predicate narrows on. The map handles the names differing; the
   COLUMN is what has to survive, so reconcile checks the mapped input's param column reaches it.

   **The same physical table twice at two scopes is refused** in this slice, naming the table: a
   `paramMap` keyed by input name cannot say which use it means, and input aliases would be a metadata
   change every stage has to learn. A self-join at ONE scope is unaffected.

   **Demand travels with it, and composes.** A subscription to a scoped virtual table resolves its
   scope the way a source subscription does (the same trust boundary, the same resolver — the table's
   declared params are carried on its handle), translates it through `paramMap`, and contributes the
   resulting PHYSICAL scopes. A join contributes two. A virtual input composes: its own `paramMap` is
   applied to the substituted values, a literal ends that chain, and the physical scopes are deduped
   — an intermediate that does not declare a param the map above it references is a reconcile error
   naming both tables.

   **`incomplete` is the OR over the mapped scopes.** A virtual table has no materialisation of its
   own, so its data state is its inputs': if any input is truncated at a scope that maps to this
   subscription's, its rows are a prefix and it says so (slice 4c). Anything else would leave a
   truncated table the one place in this design that cannot report it.

   **Publish must learn that a virtual table may declare params at all.** Today `params` is validated
   for source tables and silently ignored on a virtual one — so a scoped virtual table publishes
   clean and serves nothing, which is the failure mode this ADR has now hit three times.

   **A pipeline that TOUCHES a scope is not servable, whether or not it declares one.** Keying that
   refusal on the table's own `params` leaves two doors to the same room: a literal-pinned input
   (whose rows still arrive from every scope the shared store holds — the tap filter is above), and
   an input param that is not `required` and nothing maps, which for a `principal` param is one
   principal's rows reaching another. `required` is a property of the DECLARATION, not of the value:
   the resolver injects a principal param whether or not it is required, so "optional" never means
   "absent" there.

   In fact **every** input param must be supplied, not only the required ones: nothing implements
   the default §1 gestures at — no `default` member is parsed anywhere — so an unmapped param does
   not mean "the source's default", it means the input is demanded with NO scope. If a default ever
   arrives, that is the rule which relaxes. And symmetrically, the own param behind a `ref` must be
   one a subscription ALWAYS carries, which is again not `required`: a `principal` param is injected
   from the session whether or not it is required (so an optional one is always there, and refusing
   it would deny on the own side what the input-side rule asserts), while a `literal`-provenance
   param is never filled by the resolver at all (so even a required one is never there).

   **Slice 3's refusal is NARROWED, not deleted.** What goes is the blanket refusal to demand a
   closure containing a parameterised table. What remains: metadata demands a virtual table's closure
   only when every mapped param resolves to a LITERAL — a fixed scope it can name — and otherwise the
   table's demand comes from its subscriptions alone, because metadata still has no scope to ask for.
   A pipeline that fails any check above is refused entirely, as it is today.

   **Cut in three, as slice 4 was.** **5a — the contract**: the metadata shape, the compiled
   `paramMap`, and every reconcile check above, with the refusal still in force — the rules are
   decidable from a definition alone, so they are testable before anything is served.

   *5a as shipped, after the design gate.* Three things it added, each closing a way for a scope to
   quietly not happen. **`paramMap` is gated at metadataVersion 1.17 and shape-checked at publish**,
   and from 1.17 a stage carries only the members its op defines — because the member whose ABSENCE
   is meaningful is the one a typo erases: a stage that meant to scope its input and wrote
   `paramMaps` publishes clean, reconciles clean, and serves every scope's rows to every subscriber,
   with nothing else in the document wrong for anything to report. Publish also refuses a map keyed
   by a table its own stage does not read. **The shape rule has one implementation** — `ParamMap`, in
   `webui-metadata`, called by publish and by reconcile — because a rule enforced in two places
   drifts, and `union` was reconcilable and unpublishable for its entire life on exactly that (#138).
   **A mapping carries a value and does not convert one**: a `ref` between params of different
   declared types is refused, and a `literal` must be of the target param's type and is coerced to
   its carrier at compile time, not at runtime — the carrier is what a scope compares on, and it is
   decided by the TARGET's declared type, which is only visible once the pipeline is compiled. That
   last one surfaced [#186](https://gitlab.com/soliscode/soliscode-webui/-/issues/186): a `decimal`
   scope is compared with `BigDecimal.equals`, which is scale-sensitive, so `1.50` and `1.5` are two
   scopes and neither matches a row carrying the other. Pre-existing, fail-closed, and not 5a's to
   fix. 5a refuses the literal kinds that walk into it: a `decimal` literal takes ONLY the string
   form, because JSON parses `1.50` as a double and the scale is gone before anything can read it.
   It is the one literal kind whose looser reading is silently WRONG rather than merely absent.

   *And the refusal 5a had to ADD.* Making publish accept a scoped virtual table made it reachable,
   and the MR review found what it reached: `VirtualTableService` serves a virtual table as a handle
   carrying no params, so `ScopeResolver` takes its declares-no-params path — an empty wire scope
   resolves to an EMPTY scope with **no membership predicate**, and every scope resident in the
   inputs' store reaches every subscriber. A `principal` param is never injected either, so that is
   one principal's rows reaching another. Fail-OPEN, from a slice whose every other rule is about
   keeping two scopes apart. So a virtual table that declares params is **not served at all** until
   5b wires them onto its handle, logged as an error rather than skipped quietly. The lesson is the
   one this ADR keeps re-teaching from the other side: **making something publishable makes it
   reachable**, and the reachable path has to be checked in the same slice. **5b — serving
   and demand**: a virtual table's params on its handle (so the resolver treats it as the trust
   boundary it is), translated physical demand, the tap filter for a literal-pinned input, and slice
   3's refusal narrowed to what remains. **5c — `incomplete`**, the OR over the scopes a
   subscription READS — which is not the same set as its demand, for the reason 5c records.

   *5b as designed, after four gate rounds.* Every round found the defect inside the previous
   round's fix, and the design converged on one idea that makes most of the rest fall out.

   **ONE ACTIVATION SNAPSHOT.** `MarketDataBackend` registered TWO metadata listeners that each
   parsed the document — one for demand, one for serving. Two parses of one document is the drift
   shape this issue has paid for repeatedly, and it is why the earlier rounds kept needing extra
   rules about windows. Activation now produces ONE snapshot — the compiled catalog, the served
   handles (each carrying its `params`), the input prefilters, the translator, the scope-contract
   generation, and the fixed-scope demand — published in one step. There is then no window in which
   a handle exists without its params, a translator disagrees with the catalog that produced it, or
   demand describes a table that was not served. The ordering constraint is that the served physical
   handles are known first and the demand contribution stays inline, ahead of the plugin host's
   demand router.

   **ONE TRANSLATOR, TWO CALL SITES, AND A LINEARIZED GENERATION.** A session keeps holding VIRTUAL
   scopes — the per-subscription membership predicate and the per-session cap both need them — and
   the translator is called at SUBSCRIBE (to validate and reject) and again at demand publication
   (to expand). A one-sided generation read is not enough: `SUBSCRIBED` is sent and conflation
   activated BEFORE the `subsLock` section that installs the binding, so an activation landing in
   between would commit a subscription validated against a contract that is gone. The generation is
   captured with the validation and re-read inside that same section, with nothing published or
   activated in between unless they still match; a mismatch closes the provisional view, deregisters
   conflation, drops the retained scope and sends a terminal STALE. **`SUBSCRIBE_UPDATE` carries the
   same guard**, because it re-resolves the live handle and would otherwise apply a new-contract
   predicate to an old subscription. A virtual table that stops being served is a **terminal fence**,
   not merely an empty expansion — retraction and fence are one event, for the reason 5a already
   established on the schema path.

   **THREE DEMAND BUCKETS, cut by "is anything still a `ref` after full recursive composition".**
   Unscoped physical inputs keep their metadata demand; a physical scope that resolves ENTIRELY to
   literals is a fixed scope metadata CAN name, and without it a pinned scoped input is never fed
   and the output is permanently empty; everything with a `ref` left is subscription demand only.
   Both metadata buckets are computed over the tables ACTUALLY SERVED and retract when serving does.
   A partially pinned input (`{tenant: literal, dir: ref}`) is the third bucket and carries both.
   Slice 3's refusal narrows to exactly that third bucket.

   **THE LITERAL PREFILTER FILTERS COMPONENTS, NOT INPUTS.** A stateless row predicate at the tap is
   fail-open — a tap carries `Patch` (changed fields only) and `Delete` (no fields at all) — so the
   mechanism is `FilterOperator`'s state machine, which materialises the full row, tracks passing
   keys and emits a delete when a row leaves. It narrows on the LITERAL COMPONENTS of a mapping:
   for `{tenant: literal, dir: ref}` it filters `tenant`, because the subscription's own predicate
   narrows on the VIRTUAL table's params and `tenant` is not one of them. It is tap-local to the
   virtual table instance — a direct subscriber shares the `MaterializedTable` but never the
   prefilter — and a rebuild re-taps and rebuilds its key set from the fresh snapshot.

   **THE SCOPE CONTRACT IS THE CANONICAL COMPOSED PHYSICAL MAPPING.** Not the output schema, and not
   the compiled spec: changing `{dir: ref "folder"}` to `{dir: ref "tenant"}` leaves own params,
   target declarations, literals, prefilters and fully-literal scopes all equal while changing the
   demand of every scoped subscription. The contract is what translation actually computes —
   per served table, each physical table id with each of its params supplied by either a typed
   literal or **the id of the virtual param that supplies it after full composition** (the `ref`
   EDGE, not merely its existence), plus every target param declaration reached on the way
   (`values`, `pattern`, `provenance`, required, column — a source constraint can tighten while all
   else compares equal), plus the prefilter predicates. Compared by value at activation; a change
   fences that table's scoped subscriptions and republishes demand, alongside the schema comparison.

   **The per-session scope cap keeps counting what the SESSION holds**, not the physical fan-out one
   scope translates to. The cap bounds a client's reach, and a client that subscribed once has
   reached once; the fan-out is a property of the document, which an author controls and a client
   cannot.

   **Cut in three for review.** *5b-i* is the activation snapshot alone — a refactor collapsing the
   two listeners into one, with no behaviour change. *5b-ii* is SERVING: the handle's params, the
   port prefilter, the scope contract and its generation, and 5a's refusal lifted. *5b-iii* is
   DEMAND: the translation at the boundary, the three buckets, and slice 3's refusal narrowed.

   *5b-iii as shipped.* **The contract IS the translator**, which is the thing worth recording: it
   already stores, per physical param reached, either the literal pinned to it or the id of the
   virtual param that supplies it after full composition, so demand is that same structure read with
   a subscription's values substituted in. A separate translator would have been a second
   implementation of the composition, to be kept in step with the one the fences compare.

   Two properties fall out of reading it that way. A physical table is demanded only when EVERY
   param it reached has a value — **a partial scope is not a narrower demand, it is a different
   one**, and an adapter handed one reads whatever the absence means to it. And a virtual table's id
   never reaches a published demand set at all, because the expansion happens at the boundary rather
   than where the scope is held: the session keeps the scope it subscribed with, which is what the
   membership predicate and the per-session cap both need.

   **One physical table, two routes, two scopes.** A table can reach one source by two paths — its
   own scoped view of it, joined against a fixed reference slice of the same source — and those are
   two demands, not one. So what is recorded per reached param includes the ROUTE it arrived by, and
   grouping is by route. (Two `ref` routes to one column are refused a level up, because both
   surface in one output column and a table cannot carry two values there; a ref route beside a
   literal-pinned one is the shape that reaches this.)

   **But a route's LABEL is not part of what a scope means.** The contract is also what an activation
   compares to decide whether to fence a table's subscribers, and a fence drops all of them — so
   renaming an intermediate must not count. The comparison is over the route PARTITION with the
   labels projected out, which keeps a diamond distinct from a merge while leaving a rename silent.

   **`permits` applies at EVERY boundary, and an intermediate is one.** A table declaring
   `values: ["/home"]` is saying its rows make no sense for anything else; a parent mapping an
   unconstrained param straight through it would serve exactly that, with the constraint live for
   anyone subscribing to the intermediate and dead for everyone reaching it from above. So the
   contract records an intermediate's declaration as a CHECKPOINT — checked by the refusal, skipped
   by demand, because demand is only ever expressed in physical tables.

   **A parameterised table is never demanded unscoped, and that rule stays the COORDINATOR's.** The
   service computes the buckets and hands them over; it does not also enforce the rule, because two
   implementations of one rule is the shape this issue has paid for repeatedly. What the service
   computes beyond the buckets is for the LOG — "waiting for a subscription" and "demanded at a
   fixed scope" read very differently to someone wondering why a table is empty.

      **Still refused: a refresh of a virtual table** (slice 4d answers `NOT_REFRESHABLE`). The mapping
   to reach its inputs' materialisations exists after this slice, but a refresh that fans out to
   several physical scopes needs its own answer for what a partial failure means, and that is a
   decision rather than a consequence.

   **5c — `incomplete` over the scopes a subscription READS.** A virtual table has no
   materialisation of its own, so its data state is its inputs'; without this a truncated table is
   the one place in this design that cannot report it. Today a subscription to a virtual table
   receives no `SUB_STATE` at all, scoped or not: the wake carries a PHYSICAL scope and the
   subscription's is the virtual table's own — empty for a table that declares no params, which
   still never matches — so the read misses and the wake never fires for it.

   Four gate rounds rejected this slice, and every round's findings were inside the previous round's
   fix. What survived is a cut in two, because the second half's self-healing DEPENDS on the first
   half's.

   **5c-i — a scope that has not been looked at stops claiming to be whole.**

   **"Open but never read" is a state, not a value.** A scope is seeded `COMPLETE` the moment it is
   opened, before any snapshot has been taken — the same assertion-on-no-authority the code already
   refuses to make four lines above, when RE-opening a scope whose rows are still cached. So
   `ScopeState` stops being a boolean carrier and becomes three-valued, `UNREAD` seeded in place of
   `COMPLETE`, and the session tier reads `UNREAD` exactly as it reads an ABSENT state: send nothing.
   That last clause is the whole slice — a third value the sender maps to `false` would be the
   preserved bug with more ceremony.

   **It is observable on its own, and the first draft of this paragraph said the opposite.** "The
   wire does not change, because the frame it replaces was never sent" is true of a scope opened for
   the first time and FALSE of the case that matters. Today a scope re-opened after a release is a
   first open, so it seeds `COMPLETE`; a first read that finds it whole is then `COMPLETE → COMPLETE`,
   which is not a transition, so nothing wakes and a client still holding `incomplete` stays holding
   it. Under `UNREAD` that read is `UNREAD → COMPLETE`, a transition, so the existing wake fires and
   the stale badge clears. **That is 5c-i's acceptance criterion**: a re-opened scope does not clear a
   truncation before anything has looked, and the first read that finds it whole does. It spans two
   modules, not one — the enum lives in the plugin host, and its readers in the session tier move
   with it.

   **It also makes an existing test honest.** One waits on the source being CALLED rather than on the
   state, with a comment saying that waiting for `COMPLETE` "waits for nothing" because the re-open
   seeds it — and that test releases first, so its re-open is a FIRST open and now seeds `UNREAD`.
   Waiting on the call returns before the answer is built, drained and applied, so the assertion that
   follows would read `UNREAD` against a real scheduler. Re-pointing it at the state is a REQUIRED
   edit of this slice, and the two comments that say the wait is vacuous go with it.

   **What 5c-i deliberately does NOT do: wake when a state DISAPPEARS.** The three release paths and
   the runtime close drop a scope's entry without telling the sink, and a first version of this slice
   made them wake — which was wrong in the most instructive way available, because the wake cannot
   change a single frame. An absent state is UNKNOWN, and 5c-ii's case 3 answers unknown with
   SILENCE; and if the scope has left the read set entirely, the membership test skips the
   subscription before the value is even computed. A mechanism whose only consumer declines to act on
   it is this ADR's oldest failure shape, met here for the third time. So it is not built, and the
   consequence is written down instead: **a read scope that disappears leaves its readers holding
   what they hold, until the next activation's re-assert.** Making that wake useful needs the
   membership test to run against the union of the previous and current read sets, which is a real
   design and belongs with the read set, not here.

   **What it does NOT discharge, and why the earlier reason was wrong.** §3b defers two features
   behind "a per-scope materialised/complete bit". `UNREAD` IS that bit — the earlier claim that it
   "lives in the plugin host" is no reason at all, since `incomplete` lives there too and reaches the
   wire fine. What is missing is a WIRE ENCODING: `SUB_STATE` carries a boolean and the third value
   is silence, so §3b still needs somewhere to put it.

   **Two consequences that are live with 5c-i ALONE, so they are recorded here rather than with the
   read set.** A pull scope that is demanded, open and never answers — a source that is down — stays
   `UNREAD`, so every subscription on it keeps whatever it last held; that is the honest outcome,
   since the truncation is neither confirmed nor refuted, and `TABLE_STATUS` is the signal that says
   the source is failing. And `onRefresh`'s readiness test is UNTOUCHED: it answers `NOT_READY` on an
   EMPTY scope state, which asks whether the scope has a materialisation entry at all, and `UNREAD`
   does not change that because the entry is registered before the first read is even scheduled. An
   open scope is precisely the one a manual read should QUEUE behind rather than be refused for — and before 5c-i
   `isEmpty()` and `!known()` were the same test, so this is a distinction the slice creates and has
   to pin.

   **And one doc that 5c-i alone makes wrong.** `SUB_STATE` is documented as silent for two reasons,
   both meaning "nothing is wrong". There is now a third — the scope has not been read — and it means
   the OPPOSITE: keep what you hold. A client implementer reading the old row would infer "whole"
   from the silence a re-opened truncated scope produces, which is backwards, so that sentence is
   amended in 5c-i. The other half of doc 08's staleness — "sent only for a table that materialises",
   which a virtual table is not — belongs to 5c-ii.

   **5c-ii — the read set, and what it means.** Gate round 5 rejected the first version of this on
   two Criticals, both inside round 4's own answers, and recommended cutting it again. It ships
   whole by decision; what follows is the design with those findings fixed, and the size is stated
   as a known review cost rather than argued away.

   **ONE ACTIVATION VALUE, not a second volatile beside the contract.** The send path needs three
   things that are computed from one document — what a scope MEANS, which tables are PULL, and what
   each served table READS — and the compiled catalog they come from is discarded once
   `onActivated` returns. Publishing them as separate fields recreates the defect
   `DemandCoordinator.Contribution` was introduced to refuse: four volatile fields are not a
   snapshot, and a send between two activations can pair route set A with classification B. So they
   ride on ONE immutable reference, replaced in the single assignment that already publishes the
   contract. A torn read is not a stale answer, it is a wrong one that stands until something else
   moves.

   **"The mapped scopes" is not the same set as the demand.** Demand is expressed in scopes a
   subscription supplies values for — §5's routed physical scopes. What a subscription READS also
   includes every UNPARAMETERISED physical table in the pipeline's closure, which supplies no values
   and therefore appears in no route. That is not an edge case, it is the likeliest shape: a pull
   source with no params has exactly one scope, it maps to every subscription of every table above
   it, and it truncates like any other.

   **So the CLOSURE is the authority, not one of two contributors.** Building the read set as a
   union of two positively-constructed halves leaves a third possibility nobody writes down: a
   physical table in the closure that is parameterised according to the frozen oracle and yet
   produces no route falls out of BOTH and is silently never read. So the pipeline's transitive
   physical closure is walked, and EVERY member resolves to one of three things: a resolved route
   (its scope), an unparameterised table (its unscoped scope), or UNKNOWN.

   **The invariant that argument rests on, written down because it spans three methods.** Every
   member of a SERVED table's closure necessarily has a registered handle, because a table is served
   only when every input is tappable, and for a source input tappable means registered. That is what
   makes "the frozen `paramsOf` can answer for every member" true, and one edit to the tappability
   rule would falsify the whole closure-as-authority argument silently. It is stated and pinned.

   **Derived from the SAME `paramsOf` the contract is** — the handle-first one, not the document.
   Several oracles for "does this table declare params" exist and they diverge under #190. Demand
   uses the frozen one, and the read set has to agree with DEMAND rather than with the document: a
   source table that gained `params` in a republish is still materialised UNSCOPED, and a read set
   derived from a fresh oracle would stop reading it with no symptom anywhere.

   **But the closure stays OUT of the contract's equality.** The contract is also what an activation
   compares to decide whether to fence a table's subscribers, and a fence drops all of them.
   Swapping one unscoped source for another cannot change what a scope MEANS — the same kind of
   not-part-of-the-meaning as the route LABELS §5 already projects out.

   **Three answers, not two, decided on the HANDLE.** 5b-iii already had to learn this
   discrimination: a PHYSICAL table (whose subscription scope IS the physical scope), a virtual table
   this activation SERVES, and NEITHER — a virtual id no adapter has ever heard of, held by a session
   whose fence has not landed yet. NEITHER yields **no read set at all**, distinct from an EMPTY one,
   and feeds case 3. Collapsing them is the trap: an empty read set is vacuously "nothing unknown",
   so it would assert the rows are WHOLE to a subscription on a table this server no longer serves.
   And "served" is decided on the HANDLE as well as the contract, because a table whose instantiate
   threw is unserved while staying in the desired set — so the contract alone would call it served.

   **Truncation WINS; only then does unknown.** Three values, and the precedence is the part a first
   draft left ambiguous:

   1. any read scope that has reported TRUNCATED → `incomplete = true`. A route that could not be
      resolved, or an input that has not spoken, does not suppress a truncation that is known;
   2. otherwise, if nothing is unknown → `incomplete = false`;
   3. otherwise → say NOTHING, leaving the client holding what it holds.

   Case 3 is the deliberate choice about a state the wire cannot express — `SUB_STATE` carries a
   boolean, so the third value is SILENCE.

   **And the asymmetry that buys is a stuck `true`, named rather than discovered.** Case 1 lets a
   known truncation beat an unknown; case 2 does not let known wholeness beat one. So a single read
   scope that is permanently UNREAD or absent — a source whose plugin failed to start, or one that is
   simply down — latches the subscription at `incomplete` even after the truncated member goes whole.
   5c-i's "keeps whatever it last held" was honest for ONE scope and stops being the whole story once
   the read is set-valued. It is accepted, because the alternative is clearing a truncation on the
   authority of a source that has not spoken, and `TABLE_STATUS: ERROR` is the signal that explains
   the wait. It is tested rather than assumed.

   **Unknown is per ROUTE, and the resolver has to SAY so.** §5 drops a route whose params are not
   all supplied and returns only the resolved ones, so a completeness check written per TABLE cannot
   tell "no route" from "one route resolved and one dropped" — and the two-routes-to-one-table case
   is one the design explicitly supports. In that case the member resolves, a per-member check
   passes, and the subscription reports whole while a whole branch of its pipeline is unfed: the same
   fail-open one level down. So the resolver returns its unresolved routes explicitly and the check
   is per ROUTE. 5a's rule that a `ref` must name a param a subscription always carries is what keeps
   it unreachable — which makes that rule load-bearing for this one, so it is named and pinned
   rather than cited in passing.

   **And a subscription that reads no pull scope at all takes case 2.** Vacuously "nothing unknown",
   so it sends `false` — which the per-sub suppression turns into silence for a client never told
   anything (4c's push-table rule, preserved without a special case) and into a CLEAR for one still
   holding `true` from before an activation left it reading no pull scope.

   **`isPullTable` is the wrong classifier, because it is a boolean.** The host answers `false` for a
   push table, a table it does not serve, a virtual id, and a source it has not reconciled yet — and
   only the first is ignorable. So the classification is three-way: absent means "not a source table
   in this document", and only PUSH is ignorable. It is derived from the ACTIVATION DOCUMENT rather
   than the host, which removes a dependency on the host having adopted demand.

   **And "the one predicate" has to be MADE one, whole.** There is no shared reader of `mode` today:
   the reconciler has a private inline copy and publish has its own on the validated form. So the
   declared feed is extracted, the reconciler's copy DELETED and re-pointed at it in this slice, and
   the extracted form carries no metadataVersion gate — that stays on the publish-side check, which
   is what makes a pre-1.16 document's `snapshot` read as push at PUBLISH and nowhere else. It moves
   WHOLE, `refreshMs` included: extracting only the mode leaves the reconciler a second spelling of
   half the rule, which is a drift half-closed.

   **The window the two oracles leave, and which way it fails.** Params come from the frozen handle;
   `mode` from the fresh document. Before the host adopts an activation, a table the document calls
   PUSH while the host materialises it as PULL is treated as ignorable and reports `false` over a
   scope that may be cut — the fail-OPEN direction. The reverse yields silence. Accepted rather than
   fixed, because classifying from the host cannot answer until a poll this path does not wait for;
   the window closes on the next wake, and #190 is where the two tiers are actually reconciled.

   **The whole AGGREGATION happens inside the send lock, and the PARITY gates it.** 4b's rule is
   "read at send time", and **a set-valued read is not a read**: two concurrent wakes can interleave
   their per-scope lookups so the one that writes last did not read last for every scope, which is
   4b's out-of-order defect rebuilt inside one frame. So deriving the read set may sit outside the
   send lock; reading the scopes' states may not. Safe as well as sufficient — the state lookup takes
   no monitor at any level, so the session's `lifecycleLock → subsLock → sendLock` order is not
   inverted. And an ODD generation means an activation is mid-teardown, with handles half-replaced
   and the contract not yet swapped: a read set derived then describes nothing. **Odd ⇒ case 3**,
   which is the same answer the subscribe path already gives, in the safe direction, and the
   end-of-activation re-assert is what makes the silence temporary.

   **NO MEMO.** An earlier version cached the read set per subscription against the scope generation.
   That is wrong twice over: the generation does not move when a `sub_id` RE-POINTS to a new scope —
   the ordinary operation — so the memo would serve the previous scope's read set to the new
   subscription, giving both wrong membership and a wrong value; and a memo filled at an ODD
   generation would be used for the whole mutation window. Keying it on `(tenure, generation)` and
   dropping it in every teardown path would fix both, and the cost it saves is speculative: wakes are
   transition-only, so the walk runs when something actually moved. A cache is not added to this
   slice. If measurement later demands one, it is keyed on the tenure and dropped beside
   `lastSubState`, for the reason 4d already paid for: **a sub id is not a durable address.**

   **The seqlock is NOT a contract identity, and this slice must not read it as one.** The generation
   is bumped unconditionally on every activation, including the exit where nothing compiled
   differently — it exists to refuse a reader that SPANNED a mutation, and it says nothing about
   whether any contract changed. So the send paths use its PARITY only. An earlier draft had them
   skip a subscription whose agreed generation was stale, which would have made every scoped
   subscription permanently deaf, because a stamped generation is never re-stamped and every
   activation moves the counter. The same misreading is already live in `SUBSCRIBE_UPDATE`, where it
   terminally drops a scoped subscription after any republish — filed as
   [#191](https://gitlab.com/soliscode/soliscode-webui/-/issues/191) and fixed there, not here. **A
   counter that moved is not a contract that changed**; where a fence is owed, the contract
   comparison already sends one.

   **The wake is evaluated FORWARDS.** A scope state change announces a PHYSICAL scope, and the
   sessions that care are found by asking each live subscription what it reads; the reverse index
   cannot be built, because a `ref` edge carries a VALUE. Membership and value are taken from ONE
   read set, so a contract republished mid-pass cannot match under one and compute under another.

   **The re-assert, and the narrower thing it is.** A subscription's `incomplete` can move with no
   materialisation moving, because the MAPPING moved, and nothing wakes for that — so an activation
   recomputes and re-sends every live subscription's data state. It is the last statement of the
   SUCCESS PATH of the listener that serves the virtual tables, through a callback injected the way
   the schema invalidator already is. The parse-failure exit owes no re-assert: it leaves the
   previous contract AND the previous classification standing, so nothing a subscription reads has
   changed. "Registered last" was the alternative and is not a rule anyone can hold — `subscribe` is
   public, nothing fails if a fourth listener registers ahead, and exceptions are swallowed — and it
   buys nothing anyway, because running after the source reconciler means the host has the new SPECS,
   not that the new scopes are OPEN. What this placement buys is exact: a fresh contract and a fresh
   served set. Freshness of the STATES is not bought at all; it is repaired by 5c-i — an absent or
   `UNREAD` scope takes case 3 and says nothing, and the first read of every newly-opened scope moves
   the state and wakes.

   It is dispatched over the same broadcast pool the other per-session pushes use rather than inline
   on the metadata thread, which would hold that thread across every session's send lock — and it is
   null-guarded, because the listener is reconciled synchronously at registration, before the session
   manager exists. That the fence and the re-assert are both pooled is why a NEITHER read set is
   reachable at all: pool tasks are mutually unordered, so a re-assert can run before the fence it
   was queued alongside lands. (An earlier draft argued this from "the fence goes through a pool and
   the re-assert does not", which is no longer true of either.)

   **`ResumableSession` is at its file-length cap, so the slice says what it extracts.** Not the
   delivery tier: moving `lastSubState` and the two monitors out would carry the locks by reference
   and orphan the runtime lock-order check that guards them, which is the "a check that cannot fail"
   shape this issue has paid for repeatedly. What comes out is the NEW logic — a pure collaborator
   that takes the activation value and a state lookup and returns the three-valued answer, testable
   without a session at all — leaving the send method a call. That is a net REDUCTION in the file and
   it touches no lock. (The `lastSubState` javadoc claiming it is guarded by the send lock is already
   half true, since two teardown paths mutate it outside; corrected in passing.)

   **Doc edits this slice owes.** `SUB_STATE` is documented as "sent only for a table that
   materialises", and a virtual table has no materialisation of its own. Its "scope-derived,
   subscription-addressed, so two subscriptions on one scope always carry the same value" — and
   `ScopeState`'s own javadoc saying the same — stop being the whole truth once a virtual
   subscription aggregates a SET: two subscriptions on one VIRTUAL scope still agree, but the value
   is no longer one scope's. And `NOT_READY`'s gloss ("a pull table whose first read has not landed")
   is stale after 5c-i: it means "no materialisation holds this scope", and an open-but-unread scope
   is deliberately refreshable.

   **A deferral this makes visible.** A virtual subscription can now render `incomplete`, while
   `REFRESH` still answers `NOT_REFRESHABLE` for any virtual table — so the slice gives a user a
   state with no affordance to clear it. The read set is exactly what a virtual refresh would need to
   fan out; what it still lacks is an answer for partial failure, which is a decision rather than a
   consequence. Recorded, not fixed.

   **An acceptance fixture, named.** No bundled app declares a virtual table over a scoped or pull
   source (#189), so the headline case has no exerciser unless the slice builds one: a virtual table
   over the truncating pull fixture, patched into the dev-harness document at test time, plus a
   scoped one over a parameterised variant so both halves of the read set are pinned end to end. The
   scoped half needs the document at metadataVersion **1.17**, where `paramMap` is fenced.

   **Known, and NOT fixed here: a source table's declarations are frozen at boot on the UI server.**
   `ServedSourceTables` derives the served set once (the recorded ADR-0021/O4 residual) while
   `MetadataSourceReconciler` feeds changed source params to the plugin host on every activation. So
   a source that gains or loses `params` leaves the UI server composing scopes from declarations the
   adapter no longer uses — which mis-keys demand and the cross-boundary refusal as well, not only
   this signal. The re-assert re-reads a contract that is itself stale, so it does not help. Tracked
   as [#190](https://gitlab.com/soliscode/soliscode-webui/-/issues/190).

   Unchanged in BEHAVIOUR, re-pointed in code: 4c's five delivery rules — the greeting, the resume
   re-assert, read-at-send-time, the per-sub suppression and never-retained-for-replay — apply to a
   virtual subscription exactly as to a physical one, because what changed is only which scopes the
   value is computed from. All FOUR callers of the per-subscription send move to a read set: the
   wake, the greeting, the resume re-assert and the activation re-assert. The client, the metadata
   schema and the frame's bytes do not change. (**Superseded by 3b-i**, which widens the frame, forces
   the greeting, gates the emit paths on the negotiated minor, and makes the resume re-assert
   unconditional for one pass.)

6. **Distributed scoped demand — DEFERRED, and the deferral is made safe rather than quiet.**
   Filed as [#205](https://gitlab.com/soliscode/soliscode-webui/-/issues/205). What ships in its place
   is one refusal, described at the end.

   **Why it is deferred, and it is not the size.** Parameterised subscriptions target sources that do
   not stream — a directory listing, a query, a REST resource — and those work today, where the feature
   is aimed. The Kafka transport is not a data source; it is the UI-tier↔adapter-tier bus, whose
   reason to exist is the high-volume push feeds this feature is deliberately *not* about. Slice 6
   would spend the largest remaining piece of work in the issue teaching a distributed tier to serve a
   capability whose target sources have no need of that tier.

   **What the gate established while this was being designed**, which is worth more than the design
   was:

   - **No Kafka UI server exists.** `webui-monolith-app` has no dependency on `webui-transport-kafka`
     and `MarketDataBackend` constructs `new InProcTransport()` unconditionally. The heartbeat, the cap
     and the publisher all live in that module, so the entry as written placed every part of itself in
     a process that only ever runs in process. The ADR already said so — "the monolith wires the
     in-process transport, which is an accident of wiring rather than a rule. Slice 6 owns re-deciding
     it" — and the entry did not mention it.
   - **The mixed-version proof was wrong in the direction that matters.** The claim was that an old
     adapter reading a new framed value yields tokens that cannot be table ids. It establishes only
     the FIRST token: `decodeDemand` splits the whole value on `\n`, and protobuf's field-1 tag byte
     **is** `0x0A`. Worse, demand is a full-set replace per server, so "demands nothing" actually means
     **retracts that server's entire demand, including every unscoped table that works today** —
     triggered by one user opening one scoped panel, and flapping back when they close it.
   - **The limits do not compose.** The union grows without any SUBSCRIBE (a metadata activation can
     turn one held virtual scope into several physical ones), the per-session cap counts
     pre-translation scopes while the value is post-translation, and "keep the previous set" over the
     bound freezes subscribe and release for **every** session on that server.

   Three Criticals, none of them about effort. The first is decisive on its own: there is nothing to
   run this on.

   **What #205 carries besides the design.** Three obligations this ADR assigns to slice 6 elsewhere
   and which a demand-plane-only reading silently drops: the Kafka snapshot path drops a request's
   params, so a parameterised PULL table — §7's motivating source — stays monolith-only whatever demand
   does; scoped `TABLE_STATUS` over the bus; and manual `REFRESH` across it. Those sites now point at
   #205.

   #### What ships instead: the failure becomes impossible to introduce silently

   `DefaultPluginHost` refuses to start a source whose tables declare params when its transport's
   `DemandView` leaves `demandedScopes()` on the SPI default. A descriptor is a claim and the override
   is the capability — the same rule as `refuseUnwidenedPlugin` and `overridesRefuseScope`, for the
   third time in that class, applied to the transport instead of the plugin.

   **It guards a configuration that does not exist, and that is the point.** A parameterised table can
   only be declared in metadata, which only the monolith reads, and the monolith is hardcoded to the
   in-process transport; the adapter — the one process that runs Kafka — has no syntax for params at
   all (`AdapterProperties.Table` has no params syntax, and the module has no metadata
   dependency — since #217 it does carry `sourceOptions`).
   So no deployment can reach it today, and the guard cannot fire.

   What makes it worth writing anyway is the shape of the failure it replaces. Not a crash: the SPI
   defaults drop params on publish and fabricate unscoped ones on read, `SourceRuntime.applyDemanded`
   then refuses the unscoped demand for a parameterised table, and the result is a panel that never
   fills with a WARNING inside the host as its only trace. And it becomes reachable at exactly one
   moment — when the UI-server transport is made selectable, which is the first thing #205 must do.
   Whoever does that is reading transport wiring, not demand semantics, and has no reason to look here.
   The guard is what finds them.

   The accept direction is tested alongside it, which is what keeps it from being a check that always
   fires.

   **Three things it does not do, said here rather than left to be discovered.** It refuses the SOURCE,
   not the table — a source serving five tables of which one declares params loses all five, where today
   four would still be fed. That matches `refuseUnservableParams`, but there the fault is an operator's
   declaration and here it is a property of the deployment, so the collateral is a different argument
   and worth stating. It checks one half of a two-sided capability: `DemandPublisher.demandScopes` has a
   lossy default too, and the host never creates a publisher, so a transport overriding the view's
   accessor but not the publisher's would pass. And it buys no saving on the `demandView()` call — the
   router asks for one on the first source whatever it declares; ordering the params check first avoids
   a second call, not a first.

7. **The filesystem source in demo-system.** The motivating case, where §6's boundary stops being an
   argument and becomes code — the source and the table, **not yet a panel**. A view param's only
   control kind is a `dropdown` populated `from` a table, and there is no table of directories; using
   `files` itself would be circular, since listing one needs a scope already chosen. So presenting this
   table needs a control kind that does not exist (a text or path input), which is its own work and is
   filed. The slice therefore proves the source and the boundary, and does not yet prove the panel.

   What it builds is a `SNAPSHOT`-capability plugin implementing one method — the host drives it on the
   declared cadence and hands it the scope in `SnapshotRequest.params` — plus the table and source in
   `demo-system.json`.

   **The confinement is the whole of it.** A **root** from the data source's `config` — the per-source
   map the reconciler populates and resolves `${ENV}` in, read at `init`, with **no default**, so an
   operator names a directory or the source does not start. (§6 said `sourceOptions`; corrected above. Since
   #217 that map IS populated and DOES resolve `${ENV}`, so the original reasons are gone — the root
   stays in `config` because a confinement bound is per-SOURCE, not per-table.)
   `snapshot` resolves every `dir` beneath the root and refuses anything that escapes **after**
   normalisation, on **every read** — not once at subscribe, because symlinks move between one read and
   the next, and because two paths reach a materialisation without any subscribe of their own: a
   virtual table's scopes are translated before they become demand, and a resumed session keeps its
   held scopes across a detach.

   **What this slice does NOT do, and the gap it leaves.** §6 also requires that a refused param be a
   rejected subscription rather than an empty table — "'you may not read that' and 'that directory is
   empty' are different facts". It cannot be honoured here. A pull source's only channel is `snapshot`,
   whose throw is contained by design ("emitting deletes because a source threw would turn a transient
   error into data loss"), and the scope then stays `UNREAD`, which §5c maps to **`pending`** — a
   subscription that says "not yet" forever. So a refused directory shows a spinner, not a reason.

   That is a real deviation from §6 and it is filed rather than hidden. It is **message quality, not
   containment**: the source still refuses to read outside its root, every time. And the message cannot
   be made complete in this slice anyway — a virtual subscription over this source is translated before
   it becomes demand, so the seam would have to be given that translation before it could say anything
   about one. (Slice 8 establishes that this is cheap rather than impossible — the session already
   holds the contract that does the translating — and covers it.) Three design rounds went into
   that seam and each fix introduced a new defect; the source is worth more than the spinner is worth
   avoiding, and the seam is its own slice with its own gate.

8. **A source-refusable scope** — the §6 message. Round 1 of this design was rejected; what it got
   right was the seam (SUBSCRIBE), the neighbour (`scopeContract().refuse`) and the fail-open
   direction. What follows corrects it, and the corrections are the interesting part.

   **What the slice adds.** One default SPI method, one host method behind a backend forwarder, one
   ask on the SUBSCRIBE path, one implementation of it in the filesystem source, and one proto
   *comment*. The wire is unchanged: `SUBSCRIBE_REJECT_CODE_INVALID_PARAMS` already exists, so there
   is **no protocol minor bump and no client change**.

   ```java
   // webui-datasource-spi, DataSourcePlugin — additive. The host's supported version, which is the
   // number that moves, is HostSpi.VERSION in webui-plugin-host: 0.3.0 → 0.4.0.
   default Optional<String> refuseScope(TableSpec table, FieldMap params) { return Optional.empty(); }
   ```

   Empty means *"nothing I can say against this scope"* — which is what every existing plugin says,
   and why the default is not "serve it": a plugin that has not implemented this has not consented to
   anything, it has declined to answer.

   `(TableSpec, FieldMap)` rather than a request record, unlike `subscribe`/`snapshot`. Those carry a
   record because they take three things that evolve independently (`params`, `filter`, `maxRows`);
   this takes one. If it ever needs a second, the SPI already demonstrates the additive path — a new
   default overload delegating to this one, exactly as the scoped `subscribe` was added.

   #### What the answer IS, said where an implementer reads it

   §6 puts an implementer's responsibility on the SPI *"where an implementer will read it"*, and this
   method needs that more than any other, because its name invites the wrong conclusion. A plugin
   author who sees `refuseScope` has every reason to treat it as **the** validation hook and to stop
   confining inside `snapshot` — which is how a best-effort message quietly becomes the only check.
   So the javadoc says, normatively: **advisory, best-effort, and it may not be called at all** (the
   host skips it entirely for a plugin that does not override it, and skips it whenever no instance is
   live); it is never a substitute for confining on every read. A comment in the host would be read by
   nobody who could get this wrong.

   #### The facts this rests on

   Cited by **symbol**, not by line, except where position IS the claim. A fact table exists so a
   reviewer verifies rather than discovers, and a table of line numbers stops doing that on the first
   commit that touches the file — this one went stale during its own implementation.

   | Claim | Established by |
   |---|---|
   | `SUBSCRIBE` is the only client path that establishes a scope. `SUBSCRIBE_UPDATE` re-applies the held one via `scopeFilterFor(subId)` and never reads `getParamsMap()`. | `ResumableSession.onSubscribeUpdate`, `.scopeFilterFor` |
   | The per-scope state map cannot answer: `scopeStates` is written from `reconcile()`, reached from `reconcileDemand`, reached from the `DemandRouter` poll — all *after* the subscription registers its scope. | `DemandRouter.poll` → `SourceRuntime.reconcileDemand` → `.reconcile` |
   | `SourceRuntime.activePlugin()` cannot be the accessor: it is `synchronized`, and `reconcileDemand` holds the same monitor across `dataSource.subscribe`. **Only that half**: `openMaterialisation` explicitly schedules `snapshot` off the monitor and says why, so for a *pull* source there is no plugin call under the monitor at all. The conclusion stands on the `subscribe` half alone. | `SourceRuntime.activePlugin`, `.reconcileDemand`, `.reconcile`, `.openMaterialisation` |
   | The host already routes a question by table id across sources, over a `ConcurrentHashMap`. | `DefaultPluginHost.sources`, `.isPullTable`, `.allowManualRefresh` |
   | **A descriptor is a claim; the override is the capability** — and the host already detects an override by reflection, once, at start. | `DefaultPluginHost.refuseUnwidenedPlugin` (`scoped.isDefault()`) |
   | The executor-plus-deadline shape exists, with ONE deadline — absolute from submission — across the calls of a single invocation. | `DefaultPluginHost.runActions` |
   | The reject code exists; its documented meaning does **not** yet cover this — five framework-side cases, none of them "the source refused". | `SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_PARAMS` and its comment |
   | `ResumableSession` reaches the host only through `backend`, whose forwarders all guard `host == null`. | `MarketDataBackend.host`, `.isPullTable`, `.allowManualRefresh` |
   | A rejection at the chosen point leaves a live re-SUBSCRIBEd sub id untouched, because the teardown is later. **Position is the claim here, so it is cited by position**: in `ResumableSession.onSubscribe`, `scopeContract().refuse` → the scope ask → the filter compile → the teardown → `SUBSCRIBED`, in that order (since #358 the first two are its `refusedForInputs` and the last two its `install`, called in that order). | `ResumableSession.onSubscribe`, read top to bottom |
   | **No client change**, end to end: a reject before `SUBSCRIBED` is terminal, and the panel renders the message. | `worker-core.ts` `MsgType.SUBSCRIBE_REJECT` (`terminal = !confirmedSubs.has(...)`); `table-view.ts` `channel.onReject` |

   #### Placement

   In `ResumableSession.onSubscribe` (its `refusedForInputs`, since #358), immediately after `backend.scopeContract().refuse` returns null
   and **before** the filter compile — the same position, and for the same two reasons, as the check
   it follows: a rejected scope should not pay for a filter compile, and nothing may be torn down
   before a rejection that must leave the live subscription intact. It is before `SUBSCRIBED`, so the
   reject is terminal rather than the post-confirmation kind the client deliberately ignores.

   It is also **after `allowSubscribe()`** (`:1093`), which matters and is not incidental: the ask is
   the only place a client can make the server touch a filesystem, so it must sit behind the SUBSCRIBE
   rate limiter rather than in front of it.

   #### Which scopes are asked about

   Only a subscription whose **resolved scope is non-empty** is asked about at all. An unparameterised
   table has no question to put, and asking anyway would hand a plugin an empty `FieldMap` with no way
   to read it as "no question" — an implementation that turns any `confine` throw into a refusal, which
   is exactly what this slice specifies, would reject every such subscribe. (Round 1 had this gate and
   round 2 dropped it while rewriting the section; it is a ruling here rather than a clause so that it
   cannot be dropped again.)

   Given a scope, the scopes asked about are the **physical** ones the subscription implies — for a
   virtual table too, which an earlier draft excluded for a reason that was simply false.

   The translation reads `reached`, and reads it from **`ScopedLookup.contract()`** — the contract read
   *with the generation this subscribe is validated under* — not from a fresh `backend.scopeContract()`.
   That distinction is the one this ADR's gate has already made three times: validating under
   generation A and then reading B stamps a subscription as having agreed to something it never saw.
   `physicalScopes` needs nothing but `reached(tableId)`, so the translation takes a `Table` and the
   question does not arise.

   ```
   translated = VirtualScopeContract.physicalScopesOf(read.contract().reached(), scope)
   asked      = translated.isEmpty() ? { TableScope(tableRef, scope) } : translated
   ```

   **One branch, three right answers.** An empty `reached` set means "reaches no physical scope", which
   is equally true of a source table, of a served virtual table over unparameterised inputs, and of one
   this activation no longer serves. The first wants identity; the other two want something that routes
   to no source — and identity *is* that, because no source serves a virtual table id. So neither
   `servedVirtual` nor `physicalTables` is needed, and there is no second lookup to keep in step.

   A fan-out of N scopes shares **one deadline, absolute from submission** — the part of `runActions`
   that is easy to get wrong, since a per-future relative timeout would give N × 1s. Any input's
   refusal rejects the subscription: an output composed from a scope the source will not serve is not a
   narrower answer, it is a wrong one.

   **The message names the input only when this session could read it itself.** Naming it is what makes
   a composed refusal actionable, and the id of a role-gated table is not this slice's to disclose —
   `files` carries `requiredRoles: ["system.read"]`. Today that discloses nothing new, because
   `MetadataFilter` does not yet strip table *definitions* and existence is already inferable; but that
   stripping is a filed hardening, and when it lands nothing would point back here. So the condition
   goes in now, with `authorizer.canSubscribe` already in hand at the call site, and the alternative is
   "an input table".

   No bundled app declares a virtual table over a scoped source ([#189](https://gitlab.com/soliscode/soliscode-webui/-/issues/189)),
   so this half is pinned at three altitudes rather than left to one: the translation in
   `VirtualScopeContractTest`, the host ask in the plugin-host module, and — the branch this slice
   actually writes — in `SwpScopedSubscriptionTest`, the existing session-level harness, which is where
   the identity-vs-translation choice, the generation-pinned contract and the input naming are visible
   at once.

   #### The message: ONE reason, or the boundary gets wider

   This is what round 1 got wrong, and it is the whole risk of the slice. `FilesystemPlugin.confine`
   produces five distinguishable outcomes, and two of them differ **only by whether a path outside the
   root exists**: `../../etc` resolves and fails the `startsWith` (`:229`, *"escapes the source's
   root"*); `../../nope` does not resolve at all (`:222`, *"no such directory under the source's
   root"*). Under slice 7 that distinction was a log line. Putting it on the wire would hand any
   session holding `system.read` **a filesystem-existence oracle for arbitrary paths outside the
   operator's bound** — a slice whose purpose is to honour §6 widening the boundary §6 exists to hold.

   There is a second leak in the same place, and it is the reason "the existing messages already hold
   this line" was not good enough: `confine:222` attaches the `IOException` as the **cause**, and
   `toRealPath` throws `NoSuchFileException`, whose `getMessage()` **is the absolute resolved path**.
   The top-level string is clean; the object is not. Any implementation that renders a cause —
   `toString()`, a root-cause chain, `"reason: " + cause` — publishes the configured root.

   **The rule goes on the SPI, not on this plugin.** Collapsing `FilesystemPlugin`'s outcomes fixes
   the site; the next plugin to implement `refuseScope` — a SQL source refusing a tenant, an HTTP
   source refusing a host — would reinvent the defect from the advisory rules alone. So the javadoc
   carries it as a fourth normative point (*the answer is attacker-observable and must not
   discriminate among failure modes that reveal state outside the source's own bound*), and it is what
   the slice's **TCK entry** asserts: that `refuseScope` is total, and that two scopes refused for
   reasons differing only in outside-the-bound state produce the *same* string — by equality, never by
   pattern, because the leak is a difference and only a comparison can see one.

   So the ruling is **collapse, not redact**:

   - `refuseScope` returns **one constant reason** for every `confine` failure, discriminating nothing
     — *"'dir' is not a directory this source can read"*.
   - The discriminated detail, with its cause, goes to the **log** and only the log.
   - The host **truncates** any plugin's reason to 256 characters, because a plugin's string is not
     the framework's to trust.

   Collapsing settles two other questions at once, which is how it is known to be the right cut rather
   than a patch: the cause can never be rendered because nothing renders the exception, and the client
   learns exactly what §6 entitles it to learn — *that* it may not read this, never *why*.

   **A `dir=""` does not need a rule of its own**, and the round-2 review's finding that it did was
   checked and does not hold. The premise was that §7 makes a missing required param UNSET rather than
   a reject, so turning blank into a terminal reject would destroy the panel a future path-input
   control lives in. But §7's UNSET is a rule about the **client**, which does not subscribe until it
   has a value; server-side, `ScopeResolver` already *refuses* a SUBSCRIBE that omits a required param
   (`ScopeResolver:148-151` → `rejectParams`), and the proto comment on `INVALID_PARAMS` names that
   case explicitly. So before this slice, an omitted `dir` was already a terminal reject and a blank
   one was a silent spinner — and slice 8 makes the two consistent rather than making either worse.
   Deciding that blank *means* absent would also be the framework claiming knowledge §6 says it does
   not have: only the source knows `dir` is a path. The obligation this does leave is on the filed
   path-input control, which must omit the param until it has a value — recorded there, not here.

   **Three weaker discriminators survive, and are accepted.** Refuse-versus-*serve* still differs for
   a path outside the root on a hung mount, because a timed-out ask fails open — a narrow mount-state
   oracle. `toRealPath` is timed by the subscribe round trip, so resolution cost outside the root is
   observable. And a composed refusal that NAMES its input differs in shape from one that does not, so
   a client with a view over several inputs can tell that the input it may not read is the one that
   objected — it learns which, never what, and the subscription is refused either way. All three
   are inherent to answering a question synchronously at all, all three are far weaker than a
   sentence that names the outcome, and the only fix for the first — treating a timeout as a refusal —
   would invert the fail direction, which is worse. Named so they are not rediscovered as new.

   **The transient case is deliberately terminal.** `refuseScope` reports I/O-derived outcomes too, so
   a directory that is merely not mounted yet now ends the subscription where slice 7 healed it on the
   next 5-second cadence. That is §6's own rule (*"a directory that does not exist is a rejection
   too"*), and a terminal reject showing a reason invites the re-subscribe that fixes it, where the
   alternative is a permanent spinner that does not. The re-subscribe is a *user* action, not an
   automatic one: a terminal reject replaces the panel's content with the reason.

   #### One rule, two entry points

   `refuseScope` calls the existing `confine(dir)` and converts *any* throw into the constant reason.
   It does not re-derive the rule: a source that validated one way at subscribe and another way at
   read is the two-gate drift this repo has paid for before, and routing both through `confine` leaves
   nothing to drift.

   #### The five rulings

   1. **A plugin that does not override `refuseScope` is never asked.** Detected once, at start, by
      the same reflection `refuseUnwidenedPlugin` uses, and recorded on the source controller. This is
      not an optimisation: there are **two** parameterised tables today, not one — `threads` (`pid`,
      `system-info`) and `files` (`dir`) — and `threads` is the process drilldown, the most-clicked
      scoped SUBSCRIBE in the repo. Without the short-circuit every one of those pays routing, a
      thread hop and a deadline to be told the default answer. With it, `threads` pays a map lookup
      and a boolean.

      Two things are borrowed from `refuseUnwidenedPlugin` and two are deliberately **not**. It is
      *not* gated on `Capability.SUBSCRIBE` — that method's first line returns early for a plugin
      without it, and `FilesystemPlugin` declares `SNAPSHOT` alone, so copying the shape would
      silently disable the feature for its only implementer. And a missing method (a plugin loaded
      against a mismatched SPI jar) means **never ask**, not *refuse to start*: refusing at boot over
      a message-quality feature would be a far worse failure than the one it reports.
   2. **No live instance ⇒ no refusal; the subscription proceeds.** "Absent" is indistinguishable here
      between a source mid-restart, a source whose root was never configured, and a source in another
      process entirely — the distributed case, where the UI tier's host has no entry for the table
      (`webui-adapter-app` depends on `webui-plugin-host`, not `webui-protocol`; it serves no
      sessions). Refusing on absence would make every source restart reject every new subscription to
      its tables. The same answer covers the pre-`init` window, via the `host == null` guard the
      backend forwarders already carry.
   3. **A timed-out answer may do nothing.** Its future is cancelled and its value never read; nothing
      looks at it, so a late return cannot reject a subscription already confirmed. Weaker than
      `abandonTimedOutAction`'s fencing and sufficient, because the ask mutates no host state. The
      cost is honest: the hang this exists for is `toRealPath` on a stale mount, where the interrupt
      does **not** unblock the thread, so each timed-out ask leaks one virtual thread and one fd for
      the life of the mount.

      **Measured, because a deadline is a claim about time.** An abandoned ask costs the deadline plus
      a fixed ~0.1–0.15s, not a multiple of it: at deadlines of 20 / 100 / 400 / 1000ms the call
      returned in 126 / 175 / 521 / 1145ms. So the deadline does bound the call, which is the property
      the session tier needs — it is what keeps a SUBSCRIBE from holding `lifecycleLock` — and the
      overhead is additive rather than compounding. Worth having as a number: it was read as a 5×
      multiplier from one test's wall time before anyone varied the deadline.
   4. **A throw is contained**, logged at WARNING against the source, read as no answer — the same
      doctrine as `snapshot`, because a plugin defect must not become a user-visible rejection of a
      legitimate subscription.
   5. **`refuseScope` may be called concurrently with `stop()`**, and a plugin that cannot answer then
      returns empty. This is forced, not chosen: `SourceSupervisor.stopInstance` fires
      `onDeactivate()` (which nulls `active`) *before* it schedules `stopping.stop()`, so a lock-free
      reader that captured the instance a moment earlier can be inside `refuseScope` during or after
      `stop()`. `DataSourcePlugin`'s *"strictly init → start → serve → stop"* and `plugin-spi.md`'s
      concurrency list (which today exempts only `health()` and `stop()`) are both **edited in this
      slice** to say so. Harmless for today's `FilesystemPlugin` — empty `stop()`, `volatile root` —
      and not harmless for slice 9, which adds watches to this exact plugin.

   #### Memory model and executor, decided rather than cited

   Round 1 said "a lock-free read is established practice" and pointed at `serves`/`isPull`. Those
   read `private final Map<String, Table> tables`, assigned in the constructor — final-field safe
   publication. `active` is `private Plugin active` (`SourceRuntime:111`), mutable, non-final,
   non-volatile, written under the monitor at `:351`, `:359`, `:407`, and the class javadoc says in
   terms that *"the active instance … is guarded by `this`"*. The precedent does not transfer.

   So: **`active` becomes `volatile`**, with a new lock-free `currentPlugin()` beside the
   `synchronized activePlugin()` that keeps its meaning for the command path, and
   **`SourceRuntime`'s class javadoc is amended in this slice** — a guard whose documentation still
   claims it is held is worse than no documentation. A reader may observe null (never started, or
   deactivated) or an instance being stopped; ruling 5 covers the second and ruling 2 the first.

   **The executor is a single shared `newVirtualThreadPerTaskExecutor` on the host**, one task per
   ask, one deadline — absolute from submission — shared across a subscribe's fan-out, closed with the
   host. Not per-call like `runActions`: that runs on a rare host-driven event, whereas this is
   client-reachable, so allocating an executor per SUBSCRIBE would be a per-request cost for what is
   usually no asks at all.

   **What bounds it is a semaphore, because the thing that needs bounding is not concurrency.**
   Ruling 3 is honest that an abandoned ask leaks a thread and a descriptor *for the life of the
   mount* — so leaked work **outlives its deadline and accumulates**, and a bound on what is being
   waited for says nothing about it. Nor does the subscribe limiter: the session thread blocks for the
   deadline, so the real rate is ~1/second per session, well under `subscribesPerSecond` (50). Across
   S sessions and a mount wedged for H seconds that is S×H threads and descriptors, unbounded in both.
   A permit is therefore taken for the life of the **task**, from a pool of 64, and exhaustion needs no
   new ruling: not asking is one of the ways of getting no answer, and every one of those already
   serves the subscription.

   **Its own deadline**, not `runActions`': 30 seconds is a reconcile budget. The setter is **public**,
   like `setManualRefreshFloor` — it is a number an operator may need on a slow network filesystem, and
   it is the one the SUBSCRIBE-path test in the session tier must shorten to reach the abandon path,
   which a package-private seam (`setReconcileActionTimeout`'s scope) would put out of reach.

   #### What blocking the subscribe thread actually costs

   Round 1 claimed "one session" and that is not what the code says. `@OnMessage` is single-threaded
   per session and the fan-outs do run one task per session on an unbounded `newCachedThreadPool` —
   but two takers of `lifecycleLock` are neither: `SessionManager.retention` is a **single-threaded**
   scheduled executor whose task calls `teardownIfStale` (`ResumableSession:582`), and `shutdown()`
   calls `endNow` (`:594`) inline for every session.

   The conclusion survives on a better argument: `lifecycleLock` is **already** held across `send` —
   a synchronous socket write that is unbounded under client backpressure. A one-second ceiling is
   strictly smaller than what that lock already tolerates, on a path already behind the rate limiter.
   That is the fact the design rests on, rather than a blast radius that is not true.

   #### What this slice does NOT cover

   - **A scope that becomes refusable after SUBSCRIBE.** The ask fires once. A symlink repointed
     (slice 7's own reason for confining on *every* read), a reconfigured root, a directory removed —
     each reverts to today's spinner. Containment is unaffected; the message is what is missing, and
     only for a scope that was legitimate when it was opened.
     [#201](https://gitlab.com/soliscode/soliscode-webui/-/issues/201) closes on this slice, whose
     subject is the subscribe-time message; this residual is recorded here rather than left implied.
   - **An old client**, which cannot be rejected for a param it never sent — unchanged by this slice.

   #### SPI lockstep, and why the build will not catch it

   `HostSpi.VERSION` → `Version.of(0, 4, 0)`, and its comment — which today asserts *"the plugins in
   this repo deliberately stay where they are: they do not use the new surface"* — stops being true of
   the filesystem plugin and is rewritten. `server/webui-datasource-filesystem/pom.xml`'s
   `<solis.spi.version>` and `FilesystemPlugin`'s hard-coded `Version.of(0, 3, 0)` descriptor move
   with it, plus `plugin-spi.md` and a TCK entry.

   **None of that is enforced.** Load policy is *same major, host minor ≥ plugin minor*, so leaving
   all three at 0.3.0 still loads, `FilesystemPluginPackagingIT` still passes, and the plugin merely
   declares a contract it was not built against — silently. The lockstep is a convention with no gate,
   which is exactly the shape this repo has been bitten by, so it is written down here rather than
   trusted to a green build.

9. **`invalidate`, and the release signal it cannot exist without** (§4's fourth freshness trigger).
   Optional by §4's own words — "a source that implements none of this is still correct; it is simply
   only as fresh as its triggers" — so nothing bundled changes behaviour and the filesystem source
   still refreshes on cadence and on demand.

   **Shippable alone, leaving nothing worse**, and the sentence is owed because this is the one place
   it is contestable. Both methods are `default` no-ops and no bundled source implements either — but
   "no implementer" does not by itself make the new code unreachable, and an earlier draft claimed it
   did. A default `scopeReleased` would still be scheduled and called on **every** pull-scope release,
   and `files` and `threads` are both pull tables, so that is work on every navigation rather than a
   dead branch.

   What makes it true is the short-circuit slice 8 already built for exactly this:
   `overridesRefuseScope` decides from the plugin CLASS, once at start, whether there is any point
   asking. `scopeReleased` gets the same reflection — but **not the same home**: that flag lives on
   `SourceController` because its consumer is the host's ask path, which iterates controllers, and this
   one's consumer is `reconcile`'s release branch inside `SourceRuntime`, which holds no reference to a
   controller at all. The precedent that fits is one line above it in the same method: `subscribeCapable`,
   a descriptor-derived boolean computed in `startSourceLocked` and passed into `SourceRuntime.create`.
   With it, the release path really is unreachable for every source in the repo, and the sentence above
   is a fact rather than a hope. What the slice costs is two SPI methods
   with no production user; what that buys is the prerequisite the watch cannot be built without,
   exercised end to end by a fixture exactly as slice 5c-ii's read set was, and for the same reason
   (#189).

   **Two signals, in opposite directions, and the slice is both or neither.**

   ```java
   // PluginContext — plugin → host: "what you hold for this scope is stale"
   default void invalidate(String tableId, FieldMap params) { }

   // DataSourcePlugin — host → plugin: "that scope is no longer open"
   default void scopeReleased(TableSpec table, FieldMap params) { }
   ```

   The asymmetry is deliberate: every host→plugin call takes the `TableSpec` (the plugin is being told
   about a table it serves), and every plugin→host call names the table by id and is routed by the
   caller's own source — see the routing rule below, which is why an id is enough there and would not
   be enough anywhere else.

   §4 sketched the first as `invalidate(String, Map<String, FieldValue>)`. `FieldValue` is a *protocol*
   type and the SPI does not use it: a plugin already receives its scope as a `FieldMap`
   (`SnapshotRequest.params`), so handing it back in another shape would make every source convert a
   value it was just given. **§4's own code block is corrected by this slice** — leaving the normative
   section contradicting the plan section is how the next reader implements the wrong one.

   **Why the second is not a separate slice.** A source that watches must stop watching, and nothing
   tells it when. Shipping `invalidate` alone hands every implementer a leak whose first symptom is a
   watch per directory ever visited. A bounded cache was the alternative the ADR offered; the callback
   wins because the push path already has exactly it — `Subscription.close()` — and a bounded cache
   asks every source to invent an eviction policy for a fact the host already knows.

   #### The facts this rests on

   | Claim | Established by |
   |---|---|
   | The pull path's close **never reaches the plugin**: it cancels the scheduler handle, wakes waiters and FENCES, and that is all. | `SourceRuntime.openMaterialisation`'s `OpenStream`; `Materialisation.cancelWaiters` |
   | Everything `invalidate` needs already exists, and none of it takes the runtime monitor. | `SourceRuntime.refresh` → `driverFor` → `Materialisation.requestRead` |
   | **Concurrency is already bounded; RATE is not.** `requestRead` coalesces to one running plus one queued, so a flood cannot fan out — it can only keep the source reading back to back. | `Materialisation.requestRead` |
   | ...and that one `queued` slot is **shared with the manual-refresh path**, and `finishRead` dispatches it *immediately* on purpose ("the queued read starts HERE — after the click that queued it"). So the existing queue cannot express a delayed coalesce, and the debounce cannot live in it. | `Materialisation.finishRead` |
   | An invalidation for a released scope is already safe twice over: the state entry is gone, and the materialisation answers `CANCELLED` once fenced. | `SourceRuntime.driverFor`; `requestRead`'s `fenced` branch |
   | A context can reach the host indirectly, because it is built **before** the runtime exists, and it already stamps its own `sourceId` into what it forwards. | `DefaultPluginHost.startSource`; `SimplePluginContext`'s raiser |
   | `reconcile` has **two** release branches, and the second exists *because* the instance is down. | `SourceRuntime.reconcile`: the `open` removeIf, then the `materialised` removeIf |
   | `stopInstance` calls `onDeactivate()` **synchronously** and then schedules `stop()` fire-and-forget, on a thread-per-task scheduler with no ordering between tasks. | `SourceSupervisor.stopInstance`; `VirtualThreadScheduler.execute` |
   | A plugin jar does **not** carry the SPI: `webui-datasource-spi` and `webui-common` are shade-excluded, so a plugin links against the host's copy at runtime. | root `pom.xml`, the shade `artifactSet/excludes` |

   #### `invalidate`: routing, identity, and what bounds it

   **Routed to the calling source's own runtime, by `sourceId`.** Not by scanning every controller for
   one that serves the table — which is what `DefaultPluginHost.refresh` does, and what an earlier
   draft of this design pointed at. Table ids are not source-private (the runtime contemplates a shared
   table), so a scan would let one source drive reads on another's table. Plugins are trusted
   artifacts, so this is containment rather than a breach; it is also one line, and a wrong answer here
   is invisible in testing. A table this source does not serve is a **no-op with a DEBUG line**, and so
   is a **push** table — it has no materialisation to re-read, so `driverFor` finds nothing. That is
   already the behaviour rather than a new rule, but it is the kind of already-true fact that stops
   being true when nobody wrote it down.

   **The scope is the `FieldMap` the source received**, by param id, compared by content *including
   value type*. This needs pinning because `FieldMap.equals` compares values with `Objects.equals`, so
   `1` (Integer) and `1L` (Long) are different scopes — a source that *rebuilds* its params instead of
   handing back what it was given silently matches nothing. Silence is the specified behaviour for an
   unknown scope (it is an ordinary race: a scope released while an event was in flight), which is
   exactly why the unmatched case must be **logged at DEBUG naming the scope** — otherwise "correct
   race" and "your feature never worked" are the same observation. This is the [#186] lesson applied
   before it costs anything: normalise where a value is constructed, and compare what was constructed.

   **The host debounces, for the same reason it diffs.** A watch does not fire once per logical change:
   writing a file produces a burst, and an inotify consumer that re-reads per event re-reads dozens of
   times for one edit. Every watching source needs a debounce, which is §4's argument for where diffing
   belongs — left to sources, each re-implements it and gets it subtly different.

   It lives in **`Materialisation`**, not beside the host: a floor kept in a host-side map would retain
   an entry per scope ever invalidated, which for a parameterised table is per value a user ever
   navigated to — the reason the manual floor's stamp already lives there. The `Duration` lives on the
   host beside `manualRefreshFloor`, settable the same way and for the same two reasons (an operator
   may need it; a test must control it — and note that this slice's burst test LENGTHENS it, which is
   the opposite of what a deadline seam is usually shortened for). It is **250ms by default and separate from
   `manualRefreshFloor`'s second**: that one exists to stop a user hammering a button, and a source
   reporting a real change should not wait as long as a user is made to.

   250ms is also safe at **both** ends, which is a better defence than that one. It cannot flood the
   client: the conflation flush runs at 10Hz healthy and degrades to 5Hz and 2Hz under pressure, so a
   floor admitting at most 4 reads/s per scope can never outrun the frame the client actually receives.
   And it cannot flood the source, whatever it is set to, because `requestRead`'s one-running-plus-one-
   queued makes the effective rate 1/snapshot-duration — fact-table row 3, read as a bound rather than
   as a hazard.

   Shape: an invalidation outside the floor reads **immediately** and stamps; one inside the floor sets
   a pending flag and schedules **one** trailing read for when the floor expires. So a burst of N
   arriving inside one floor window produces exactly **two** reads — leading and trailing — and the
   trailing one observes the last event, which is the one that carries the change. Dropping instead of
   coalescing would discard precisely that event.

   **Both reads are requested through `requestRead()`, never `materialise()`**, and the distinction is
   the one place a silent drop can hide. `Materialisation` has two entry points and they differ exactly
   under the condition that matters: `materialise()` opens `if (running) return;` and skips, while
   `requestRead()` queues. So an implementer who reads "the floor does not live in the queue" and
   reaches for `materialise()` loses the trailing read whenever a read is still running at expiry —
   a slow source, which is the case the generation counter exists for — and loses it silently, and a
   fast test fixture never notices. The floor decides WHEN to ask; `requestRead` is HOW, and it queues
   behind a running read rather than being skipped by it.

   What row 4 of the fact table is about is the opposite error: expressing the floor as a *delay inside
   `finishRead`*, which would hold a user's click behind a source's floor and break slice 4d's
   "the queued read starts HERE" contract.

   **The two floors are independent in BOTH directions, which means a second field and not a second
   argument.** `allowManualRead` already takes its floor as a parameter and stamps `lastManualStart`
   inside one critical section, so it is what an implementer reaches for — and reusing it would make an
   invalidation spend the USER's floor, so the next Refresh click is answered `RATE_LIMITED` because a
   source signalled a change. That is the wrong reason shown to someone for something they did not
   cause. So: an invalidation-driven read does not stamp `lastManualStart`, and a manual or cadence
   read does not stamp the invalidation floor.

   The second half of that also makes the feature deterministic rather than merely tidy. If a cadence
   tick spent the invalidation floor, whether a burst produced one read or two would turn on an
   unrelated timer — a flaky test, and a flakier feature. And it is *correct* independently of
   determinism: an invalidation says "what you hold is stale", and a cadence read that STARTED before
   the change cannot answer it.

   The trailing read's handle is cancelled by the materialisation's close callback, which cancels
   exactly one handle today; a second one that nobody cancels fires against a released scope. The
   pending flag and the handle move **under `readLock`** — the monitor `answerWaiters` already sets
   `fenced` under — or a release landing between "decided to schedule" and "stored the handle" leaves a
   task the close callback has already run past and can no longer cancel. That orphan is benign, since
   it resolves `CANCELLED` through the fenced branch, but this design pins this class of ordering
   everywhere else and it is cheaper to state than to find.

   **What is NOT bounded, said rather than implied.** The floor is per scope, so N open scopes admit N
   concurrent invalidation-driven reads, and pull materialisations bypass the per-source inbound
   throttle entirely (their `OpenStream` carries a null `ThrottlingListener`). A source storming across
   many scopes is therefore bounded only by its own scheduler. That is accepted — the same read can be
   provoked by demand anyway, and a per-source cap is a second rate mechanism to keep in step with the
   first — but it is accepted knowingly, and a counter is kept for it on the same terms as
   `ThrottleMetrics`: an `AtomicLong` a Micrometer binding reads once observability lands, which is to
   say **no operator can see it yet**, and saying so is better than implying otherwise.

   #### `scopeReleased`: one branch, and one race that cannot be designed away

   **Exactly one of `reconcile`'s four release paths signals**: the branch that drops an `open` entry no
   longer demanded. The other three owe nothing, and each for its own reason —
   the `materialised` branch exists *because* a deactivate cleared `open` while the source was down, so
   there is no live instance to tell and the next one never opened the scope; `openMaterialisation`'s
   rollback is releasing something that was never opened; and on `close()` the source's own scheduler is
   closed, and plugins create no raw threads or timers of their own, so every TASK a plugin runs dies
   with it however far its `stop()` got — a reason that cannot be raced, unlike "`stop()` will run".
   (Every task, not every object: a `WatchService` is released when the discarded source is collected.
   The claim that matters holds, because a watch loop must be a scheduler task.)

   **Pull scopes only.** A push scope's release already calls the plugin's own `Subscription.close()` —
   the very precedent this callback is modelled on — so firing both would tell a push source twice
   about one release. An unscoped release (an empty `FieldMap`) is signalled like any other: a source
   that watches one unscoped table is the degenerate case of the same thing.

   The release path runs **under the runtime monitor**, where `openMaterialisation` already refuses to
   call plugin code, so the callback is scheduled. And scheduling is where the honest part is:

   > **`scopeReleased` may be called concurrently with `stop()`, and a source must make it
   > idempotent.** The narrowing above does not prevent this and an earlier draft claimed it did.
   > `stopInstance` deactivates synchronously and then schedules `stop()` on a scheduler with no
   > ordering between tasks, so a release scheduled a moment earlier can land during or after it. The
   > host does what it can — the task carries the instance the scope was actually OPENED on, which
   > `Materialisation` already holds, and re-reads `currentPlugin()` before calling, skipping unless
   > they are still the same. So a *replaced* instance is never told about its predecessor's scopes.
   > The same-instance window cannot be closed from here.

   So `scopeReleased` becomes the **fourth** method exempt from the strict `init → start → serve →
   stop` lifecycle, alongside `health()`, `stop()` and slice 8's `refuseScope`, in both
   `DataSourcePlugin`'s javadoc and `plugin-spi.md`. Slice 8 had to make exactly this edit; this slice
   owes it too and an earlier draft omitted it.

   **It may also overlap an in-flight `snapshot` for the same scope.** `runRead` re-checks `fenced` as
   the last thing before the plugin call *because it is the last thing that can be*, so a read already
   inside `snapshot` runs to completion through the release. A source that arms per-scope state inside
   `snapshot` would therefore re-arm after being told to release — the leak this slice exists to
   prevent, reintroduced by its own ordering. Stated on the SPI as an obligation: **do not arm
   per-scope state inside `snapshot` without re-checking that the scope is still yours.**

   **Neither a deadline nor a semaphore, and slice 8's two reasons have to be answered separately** —
   an earlier draft answered one of them with the other's argument, which slice 8 says in terms does
   not transfer ("what bounds it is a semaphore, because the thing that needs bounding is not
   concurrency").

   *No deadline*, because nothing waits. Slice 8 bounded its ask with one because a client's SUBSCRIBE
   thread was blocked on it under a session lock; this runs on the source's own scheduler with no
   caller holding anything.

   *No semaphore*, and this is the part that needs its own argument rather than that one. Slice 8's
   pool exists because leaked work outlives its deadline and accumulates. Here: only a plugin that
   **overrides** the method is ever called at all, so nothing accumulates for any source in the repo;
   the tasks run on that source's own scheduler and die with it; and exhaustion would have a safe
   answer anyway — skipping is sound, because the callback is advisory and a source that must be told
   is a source that will be told again on its next release.

   The scheduling call is contained, because a throw out of `removeIf`'s predicate would abort the
   reconcile mid-iteration and leave demand unreconciled — the lesson `dispatchRead` already learned
   about a scheduler that rejects. **So is the trailing read's**, for the sharper version of the same
   reason: if that schedule throws while a pending flag is set, the scope latches off and no later
   invalidation can ever schedule another.

   **The 3-arg `SourceRuntime.create` leaves `scheduler` null**, and the push release branch touches no
   scheduler today. Unreachable **by construction** rather than by policy, which is the stronger form:
   `openMaterialisation` already dereferences `scheduler` to schedule the first read, so a runtime that
   can hold a pull materialisation at all necessarily has one. The implementation cannot accidentally
   falsify that the way it could falsify a policy.

   #### Two cases that need no design, carried so round 1 verifies rather than discovers

   An invalidation **during a restart** is a no-op: `driverFor` returns the old, fenced materialisation,
   which answers `CANCELLED`, and the re-opened scope reads at `Duration.ZERO` anyway. A table **removed
   by a republish** cannot reach a live instance: `sameSource` and `isPatchOnly` both require
   `tablesEqual`, so any table change restarts the source.

   #### What this slice does NOT do: the filesystem watch

   The motivating source keeps its cadence, and the reason is measured rather than assumed. On macOS
   `FileSystems.getDefault().newWatchService()` returns `sun.nio.fs.PollingWatchService` — a probe on
   this JDK observed a 2.1-second create latency — so on the platform this repo is developed on, a
   filesystem "watch" **is a poll**, one scheduler task per watched directory inside the plugin. Adding
   it would buy the `files` table 5s → ~2s on macOS while re-implementing inside a source exactly the
   polling §4 puts in the framework; on Linux, where it is inotify, it is worth having. A
   platform-dependent win of that shape is its own decision with its own gate, and it is not what makes
   this slice useful — the SPI is, for the sources that genuinely can watch cheaply.

   #### Lockstep — and it is NOT slice 8's, in the direction that matters

   Host SPI 0.4.0 → 0.5.0. Slice 8 wrote that nothing fails if a plugin's declared version is left
   behind, and for a **host→plugin** method that is true: the host simply never calls it.

   **`invalidate` is plugin→host, and there the same mistake is a runtime failure.** A plugin jar does
   not carry the SPI — `webui-datasource-spi` and `webui-common` are shade-excluded — so the plugin
   links against the host's copy. A plugin built against 0.5.0 that declares 0.4.0 **loads** (policy is
   host minor ≥ plugin minor) and then throws `NoSuchMethodError` at its first `invalidate`, which the
   host contains and logs. The feature is then wired, declared, and silently absent: the exact shape
   this repo keeps paying for.

   So the declared version is load-bearing for anything a plugin *calls* — and it is worth being exact
   about what protects it, because an earlier draft was not. Three cases, against the policy "same
   major, host minor ≥ plugin minor":

   | declared | host | outcome |
   |---|---|---|
   | 0.5.0 | 0.4.0 | **refused at load** — the policy working |
   | 0.4.0, uses 0.5.0 surface | 0.5.0 | loads and works; the method is there |
   | 0.4.0, uses 0.5.0 surface | 0.4.0 | **loads**, then a contained `NoSuchMethodError` |

   The refusal is therefore sufficient **when the declaration is honest** — a correctly-declared 0.5.0
   plugin can never reach a 0.4.0 host, so it can never call a method that is not there. It is **not** a
   mitigation for mis-declaration: in the third row the declaration and the host agree, the policy is
   satisfied, and nothing fires. Nothing in the repo catches that case — `PluginDiscovery` reconciles
   class, descriptor and manifest against each other, and none of the three knows what surface the code
   uses.

   The honest position, rather than implying a test covers it: **no in-repo plugin calls `invalidate` in
   this slice**, so the hazard is prospective, and the first plugin here to call it is the one that owes
   a gate for it. Recorded in `plugin-spi.md`'s versioning paragraph beside the note slice 8 added.

   Also owed, and dropped by an earlier draft of this entry: the **TCK entry**, and the `plugin-spi.md`
   edit that folds in `snapshot`'s stale `Capability SUBSCRIBE:` javadoc — it still opens that way for
   what is now the pull contract.

## Testing

Each fails when the property is removed, rather than restating it:

0. A param that escapes its source's configured root is **rejected**, after normalisation, with
   `..`, a symlink out, an absolute path, and a unicode-normalised lookalike each its own case — the
   trust boundary §6 introduces, and the one place in this design where being wrong is a breach rather
   than a defect.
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
10a. A `client` param that its plugin declares `entitlementParams` refuses to start at **reconcile**
    (the descriptor is not visible at publish), and a link rule or a literal default targeting a
    `principal` param is a **publish** error (it reads only the document) — the three static halves of
    §6, each of which would otherwise be a runtime rejection at best. The `literal` case is refused
    alongside `client`: a document-wide constant grants every session the same entitlement, which is
    the opposite of one.
10b. Two scopes of one table **cannot collide on the record stream**: a param that is not a column of
    its table is a publish error (routing), and a param that is a column but not a KEY column is a
    publish error (identity). The case to write is a tenanted table keyed on `orderId` alone, which is
    the shape that merges two tenants' rows into one.
10c. A **pull** source receives its params: asserted against a source that throws when `params` is
    empty, reached through `snapshot` rather than `subscribe`. Without it the motivating source cannot
    work at all, and an earlier draft of this ADR shipped that gap.
10d. An aggregate over a scoped input whose `groupBy` omits the param columns is a **reconcile** error
    — the one way a table that declares no params of its own can still break §3's key invariant.
10e. A **re-point clears**: after navigating, the client holds only the new scope's rows, asserted on
    the store rather than the render, because a render can look right while the store holds both.
10f. A table declaring a **required bound** is UNSET until a view supplies a predicate over that
    column, and a view that cannot is rejected at publish — §1's second axis, which had a rule and no
    test.
11. A **client-supplied value for a `principal` param is rejected**, not silently overridden by the
    session's — asserted on the rejection, because an override would pass a test that only checked the
    rows and would hide a client that believes it is choosing.
12. Two sessions whose **principal params differ** get two materialisations; whose params match
    entirely, one. The entitlement is in the scope, so this is the same counting test as case 3 — and
    it is the one that proves it.
13. A **truncated** refresh emits no deletes, asserted against a source that returns `maxRows` of a
    larger scope twice: the naive diff deletes everything beyond the cut on the second pass.
14. An **overlapping** refresh discards the older generation, asserted by resolving two refreshes out
    of order and expecting the later scope's rows.
15. A **row whose key changes** arrives as a delete and an insert, never a patch.
16. Exceeding the scope limit is a `SUBSCRIBE_REJECT`, not a truncation — asserted on the frame, since
    a truncation looks like success.
17. A demand release for the last scope of a table **tombstones** the key; releasing one of several
    republishes the smaller set. The two halves differ and only one of them is the leak.
18. **No refusal message distinguishes a path that exists outside the root from one that does not.**
    Asserted by comparing the reasons for `../../<a real directory>` and `../../<a nonexistent one>`
    for *equality*, not by matching either against a pattern — the oracle is a difference, so only a
    test that looks for a difference can find it. This subsumes "the root's absolute path appears in
    no refusal message", and unlike it, it survives someone adding a sixth outcome to `confine`.
19. The refusal is `INVALID_PARAMS` and arrives **before `SUBSCRIBED`**, asserted on the frame order.
    A reject after the echo is non-terminal on the client by design, so a test that only checked the
    code would pass against an implementation that changes nothing the user sees.
20. Each of the three fail-open rulings — **no instance**, a **throwing** plugin, a **timed-out**
    plugin — serves the subscription rather than rejecting it. These need mutation-resistant tests
    more than anything else in the slice, because every one of them looks *identical* to "the ask was
    never wired up": all three are asserted alongside a fourth case on the same fixture where the same
    plugin **does** refuse, so a deleted ask fails that fourth case.
21. A plugin that does not **override** `refuseScope` is never asked, and an **unparameterised**
    subscribe to a table served by a plugin that does is not asked either. Both asserted on a plugin
    that RECORDS its invocations and is expected un-invoked — not on a counting executor, which would
    need a host seam and would still pass if a task were submitted that did nothing. Without these,
    ruling 1 and the non-empty-scope gate are invisible: being asked and answering empty is
    indistinguishable from not being asked, at every layer above the host.
22. A **re-SUBSCRIBE whose new scope is refused leaves the live subscription intact** — asserted on
    the old view still delivering, not merely on the reject frame, since the teardown ordering is what
    makes this true and a reordering would keep the frame correct.
23. A **virtual** subscription whose input scope is refused is rejected, and the message names the
    input table — and names it only when the session could subscribe to that input in its own right,
    asserted with a session that cannot. Pinned at three altitudes, because a test at only the first
    two would leave the branch this slice writes untested: `physicalScopesOf` in
    `VirtualScopeContractTest`, the ask in the plugin-host module, and the session-level choice
    (identity vs translation, the generation-pinned contract, the naming) in `SwpScopedSubscriptionTest`.
24. The refusal reaches the source with the scope the client asked for, and a **second** subscription
    at a permitted scope still succeeds — the accept direction, which a refusal-only suite cannot
    distinguish from a source that refuses everything.
25. A source's `invalidate` produces a **re-read of that scope and no other** — asserted by
    invalidating one of two open scopes and counting reads per scope, since a test on one scope cannot
    tell a targeted re-read from a whole-table one.
26. Four no-ops, each for its own reason and each **logged at DEBUG naming the scope**: a scope that
    is not open, a table this source does not serve (which must not reach another source that does), a
    scope whose params do not compare equal, and a scope whose materialisation is already fenced — the
    last of which must read as "not ours" rather than as acceptance, or an invalidation during a
    restart is counted as served and skips the very log line this case exists for. The third is
    the one worth a test of its own —
    `FieldMap` equality is by value *and value type*, so a source that rebuilds `1L` as `1` matches
    nothing, and without the log that is indistinguishable from the feature never having worked.
27. **A burst inside ONE floor window is coalesced into exactly two reads** — one on the leading edge,
    one when the floor expires — and the second **observes the last event's content**, asserted on what
    that read returned rather than on a count. A count-only test passes against an implementation that
    discards the last event of a burst, which is the one carrying the change. The window matters: a
    burst spanning two floors is three reads, so the test **lengthens** the floor rather than shortening
    it, which is the opposite of what a deadline seam is usually for. Deterministic because only
    invalidation-driven reads stamp the invalidation floor.
27a. **The trailing read is not skipped by a running one.** Asserted against a source still inside
    `snapshot` when the floor expires — the case that separates `requestRead` (queues) from
    `materialise` (returns silently), and the one a fast fixture cannot see.
27b. **The two floors do not share a stamp**, in both directions: a Refresh click immediately after an
    invalidation-driven read is served rather than `RATE_LIMITED`, and an invalidation immediately
    after a manual read still reads. A source's signal must not spend a user's budget, and the
    natural implementation — passing a different floor to the method that already takes one — does
    exactly that.
28. `scopeReleased` fires on a **demand drop for a pull scope, and on nothing else** — asserted on the
    negatives too, because that is where the rule is: not on a deactivate, not on a restart, not on a
    host close, and not for a **push** scope, whose release already calls `Subscription.close()`. A
    callback that fired on all of them would look identical on the positive case.
29. The **positive round trip**, which is what says the pair is wired at all: a fixture source stores
    the `FieldMap` it was handed in `snapshot`, later calls `invalidate` with that same object, and the
    read that follows is observed. Its counterpart — a plugin implementing neither method starts,
    serves and stops unchanged — is a compile-and-run fact rather than a behavioural one, and is
    recorded as such rather than dressed as a test that could fail.
30. **The load policy refuses a plugin that declares more than the host offers** — a plugin declaring a
    minor above the host's is refused at load. That is the whole of the protection, and it works only
    when the declaration is honest: a plugin that *under*-declares and calls new surface satisfies the
    policy and reaches a `NoSuchMethodError` the host contains. Nothing catches that, which the lockstep
    note states rather than this case pretending to cover it.
31. **A plugin that does not override `scopeReleased` is never called** — asserted on the DETECTION,
    which is the only assertable half, and this case originally asked for the other one. A plugin that
    records its invocations must override the method, which makes the flag true; a plugin that does not
    override it inherits a body that does nothing, so being called and not being called produce the
    same observation at every altitude. The case's own preamble said exactly that and then specified a
    test that contradicts it. So: the reflection is tested directly, against one class that overrides
    and one that does not, and the honest statement of the residual is that the flag's WIRING is
    covered only by inspection — forcing it true for a non-overriding plugin changes nothing anyone
    can see, which is also why doing so is harmless.

32. **A scoped table is FED over Kafka** — the defect the slice closes, asserted end to end against a
    real broker rather than on the codec: demand a scope, and the source's `snapshot` receives those
    params. Today it receives nothing at all, so this is the one case that fails before the slice and
    passes after it.
33. **A demand set with no scopes is byte-identical to today's encoding**, asserted on the bytes. §3's
    promise that an existing deployment's bytes do not move is a claim about bytes, and only a byte
    comparison can check it.
34. **An OLD decoder handed a NEW value yields no token that is a table id** — asserted over a
    HOSTILE corpus (param values containing `\n`, `\n<a real table id>\n`, and lengths chosen to put a
    `0x0A` protobuf tag mid-payload), not over one well-behaved framed value. About the decoder alone;
    "demands nothing" is the next case, and is not the same claim.
34a. **An old adapter's existing UNSCOPED demand SURVIVES a new server publishing a framed value.**
    The one that matters, and the one the first framing hid: demand is a full-set replace per server,
    so "demands nothing" is not the safe outcome — it retracts that server's whole demand, including
    tables that work today, on one user opening one scoped panel. Asserted on what the adapter still
    serves, not on what the decoder returned.
35. **A scope's value TYPE survives the round trip.** `1` and `1L` are different scopes; a wire format
    that lost the distinction would silently merge two scopes into one, which no row count reveals.
36. **Over the publisher's byte bound, the PREVIOUS set stays published** and the failure is reported —
    asserted on what a consumer reads, not on the log line. The alternative is a record Kafka rejects
    asynchronously, which leaves the adapter on a stale set with nothing but an ERROR to say so.
37. **A server that stops heartbeating is expired**, and one that keeps heartbeating is not, across
    `T` — the two halves of a TTL, and the second is the one that catches a timer that evicts the live.
38. **A heartbeat republishing an unchanged set reconciles nothing.** (Note for whoever builds it,
    corrected after being written down wrong once: `KafkaTransport.pollOnce` fires the demand-change
    listener **once per poll batch in which at least one demand record applied** — the `changed` flag is
    set per record but `fireDemandChanged()` is called outside the loop. So a heartbeat window wakes
    each adapter's router ONCE, not once per server, and the router then recomputes the union before the
    equality check short-circuits. "Reconciles nothing" is the claim; "wakes nothing" is not; and "wakes
    once per server" — the first version of this note — is not either.) Asserted on the source not
    being re-subscribed, because a TTL that woke every adapter every `H` would be a cost this slice
    added rather than a liveness property.
39. **The shipped guard** — the only behaviour in this slice that exists, and it had no case while the
    deferred work had seven. A source whose table declares params does not start on a transport whose
    `DemandView` inherits the lossy default; the SAME source does start on one that overrides it; and an
    unparameterised source is unaffected on either. The accept direction keeps it from being a check
    that always fires, the refusal direction from being one that never does. Numbered rather than
    lettered because a sub-letter in this list means a sub-case of its parent (10a–10f, 27a/b, 34a), and
    this is not a case about heartbeats.
