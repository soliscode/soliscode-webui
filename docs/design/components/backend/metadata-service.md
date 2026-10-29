# Metadata Service

## Module

`webui-metadata` (model, validation, service; persistence via `webui-repository-spi`'s
`MetadataRepository`).

## Responsibility

Stores, validates, versions, and serves Application Definitions ([07-metadata-schema](../../system/07-metadata-schema.md)):
the publish pipeline gates what enters the system, activation makes a version live and pushes
`METADATA_UPDATE` to entitled clients (O4), and a grace period keeps prior versions serving so
open panels survive breaking changes until reloaded.

## Public interface

```java
public interface MetadataService {
  PublishResult publish(String appId, JsonNode definition, Principal publisher); // full pipeline
  void activate(String appId, SemVer version);          // also used for rollback
  AppDefinition active(String appId);                    // compiled, immutable
  AppDefinition version(String appId, SemVer v);         // grace-period serving
  AppDefinition filteredFor(String appId, EntitlementsSnapshot e);  // per-session delivery
  void subscribeChanges(MetadataChangeListener l);        // engine/router/host recompile hooks
}

record PublishResult(SemVer version, List<ValidationIssue> warnings) {}
public interface MetadataChangeListener { void onActivated(AppDefinition def, DiffSummary diff); }
```

## Internal design

**Storage model.** Definitions are **versioned and immutable**: publishing never mutates —
it creates `(appId, version)` rows via `MetadataRepository` with the raw JSON, publisher,
timestamp, and a content hash; exactly one version per app is flagged active. Identical content
republished is detected by hash and short-circuits (idempotent promotion pipelines, doc 11
config promotion). The in-memory form is a **compiled** `AppDefinition`: parsed schemas,
compiled CEL programs, resolved reference graph — built once at activation and shared read-only.

**Publish pipeline** (`publish` runs on a virtual thread; admin-API and audit-logged, doc 09):

1. **Structural validation** of the document for its declared `metadataVersion`, by the hand-written
   `MetadataValidator` (compatibility rules per ADR-0015). Publish runs no JSON Schema: the published
   `@soliscode/app-schema` is an advisory editor aid, never stricter than this (ADR-0045 §S7, #277).
2. **Reference check**: every `source`/`table`/`view`/`command`/`menu` reference resolves within
   the document; plugin ids resolve to known plugins and their capabilities cover usage (a
   command targeting a query-only source is rejected here); source `config` blocks validate
   against the plugin's declared config schema (placeholders checked syntactically, not
   resolved — resolution is deployment-time, plugin-host.md).
3. **CEL type-check**: every expression (virtual-table `filter`/`derive`, defaults) compiles
   against the declared column types with the doc 09 allowlisted environment; type errors carry
   the JSON path.
4. **Cycle check**: virtual-table pipeline references form a DAG; cycles rejected with the path.
   Schema compatibility of each operator's input/output is verified along the way (union
   alignment, join key types, aggregate output schema).

   Note the split this implies, made explicit by #135 (doc 07 §Virtual tables): what publish can
   check **without a stage schema** — an operator's name, an aggregate's `fn` against the
   allow-list, its version fence, and shape rules like `by`-only-with-`last` — is enforced HERE and
   yields a precise metadata error. What needs the in-force schema at that point in the pipeline —
   a column's existence and its type — is enforced when the pipeline is compiled at reconcile.
   Both are publish-blocking for a document that reaches activation; they differ in which layer
   owns the message.
5. **Persist** the new version (inactive).
6. **Activate** (same call or separately): flip the active flag transactionally, build the
   compiled form, notify `MetadataChangeListener`s (View Engine re-instantiates changed virtual
   tables on next demand, Command Router swaps compiled commands, Plugin Host reconciles
   sources), then push `METADATA_UPDATE {version, diff hints}` to connected sessions entitled to
   the app.

Steps 1–4 are pure; a failure anywhere leaves no trace beyond the audit event.

**Versioning semantics** (doc 07): additive = minor — clients adopt live; breaking = major —
affected open panels show "reload panel" and keep running against the **prior version**, which
the service continues serving (definitions, and the View Engine keeps prior-version virtual
tables evaluable) for a configured grace period (default 24 h). The diff classifier
(added/removed/retyped per resource) computes the `METADATA_UPDATE` hints and decides
additive-vs-breaking mechanically; publishers see the classification in `PublishResult`.

**Rollback** = `activate(previousVersion)`: same transactional flip, same push; no special
pipeline since every stored version already passed validation. Roll-forward after rollback is
just another publish.

**Entitlement-filtered delivery.** `filteredFor` prunes the compiled definition to resources
whose `requiredRoles` intersect the session's roles (empty = any authenticated user): views,
tables, commands, menu items referencing pruned views (doc 09 — metadata delivery is an
enforcement point; the server-side subscribe/command checks remain authoritative). Filtering is
a cheap masked traversal of the shared compiled form, computed per session at `METADATA_GET`
and at `METADATA_UPDATE` push; ETag = content hash + role-set hash for client caching (doc 08).

> **Partially realized (#68).** `MetadataFilter` implements the UI-AFFORDANCE half at `METADATA_GET`
> (`SwpEndpoint.onMetadataGet(session.roles())`): it prunes **panels**, **actions at every scope**
> (including a `command`-target action whose target command's `requiredRoles` the session lacks, an
> `openPanel`/`intent` action whose target/handler panels were all pruned), and **menu items**
> referencing a pruned panel (collapsing empty menus + normalizing separators), **`defaultWorkspace`
> entries** naming a pruned panel (as a first-run panel, a link sink or a link source) and a
> **`chrome.eventLog`** whose `requiredRoles` the session lacks (1.24, ADR-0049), plus an **app gate**
> (an unentitled app yields a minimal, interpreter-valid doc). Note (ADR-0022): from
> metadataVersion 1.1 no menu item can reference a panel (`open-panel` removed), so the
> menu-item half of `pruneMenus` applies only to stored 1.0 documents and goes with them when
> 1.0 support is dropped. The ETag is over the filtered content +
> the sorted role set. On a `TOKEN_REFRESH` that CHANGES the session's roles, the server pushes a
> same-version `METADATA_UPDATE` nudge (the client re-fetches with its own cached filtered ETag; the
> nudge ETag is advisory). **Still deferred:** stripping the `tables[]`/`commands[]` DEFINITION sections
> (resource/command existence can still be inferred — subscribe/command enforcement stays authoritative),
> and reauthorizing/dropping already-open subscriptions on a role DOWNGRADE (a security follow-up).

**Multi-instance consistency.** UI servers poll the active-version row (and/or get a bus status
nudge) so all instances converge on activation within seconds; the grace-period rule means a
client landing on a not-yet-converged instance still gets a servable version, never an error.

## Interactions

MetadataRepository (persistence), View Engine (table/pipeline definitions, activation hook),
Command Router (compiled commands), Plugin Host (source defs per adapterGroup — adapters consume
metadata too), Subscription Manager (authorization data), Session Manager (entitlements,
push fan-out), Audit (publish/activate/rollback events — security-relevant, doc 09).

## Failure modes

- Validation failure: typed `ValidationIssue` list with JSON paths; nothing persisted.
- Repository down at publish: publish fails cleanly; **serving is unaffected** (active compiled
  definitions are in memory; doc 11 — database down leaves streaming untouched).
- Activation race (two admins): repository-level optimistic flip — one wins, the loser gets a
  conflict error.
- Push to a session mid-resume: METADATA_UPDATE rides the CONTROL lane; a missed push is healed
  by the client's ETag check on reconnect.

## Performance notes

- O4: runtime deployment with no binary release; activation latency is compile + push, target
  < 2 s for a large definition.
- Publish-path cost is irrelevant to SLOs (admin path, virtual threads); the hot-path cost is
  zero — components read compiled, immutable structures.
- Per-session filtering at connect contributes to L7 (workspace restore interactive < 3 s):
  masked traversal, no allocation-heavy copying for the common all-entitled case.

## Testing notes

- Unit: pipeline stage tests with a corpus of invalid documents (schema, dangling refs, CEL type
  errors, cycles — each with path-precise assertions); diff classifier additive/breaking matrix;
  entitlement filter against role fixtures.
- Integration: publish→activate→push observed by a connected test client; rollback round-trip;
  grace-period serving across a breaking change while a panel stays subscribed.
- Cross-version (Q3): current and previous `metadataVersion` documents both publishable.
