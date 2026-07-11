# Dynamic loading and hot deployment

**Phase:** MVP (declarative/config-tier: hot metadata publish, live additive adoption — already in
the framework); Phase 2 (runtime source reconciliation + config hot-patch, live panel re-adoption,
hot data-source plugin lifecycle); Phase 3 (custom-operator `TRANSFORM` plugins, client dynamic view
bundles)

## Summary

Dynamic loadability (G-DYN, [ADR-0021](../decisions/adr-0021-dynamic-loadability-hot-deployment.md))
is the framework goal that a **running** system is reconfigured — and extended with new **code** —
without redeploying the client or restarting the server, to the maximum extent that is safe. It
spans three surfaces, each with a **config tier** (metadata/config, hot today) and a **code tier**
(a plugin artifact, hot as the target), all driven through one lifecycle:
**discover → validate → version → activate → drain → retire**. This spec is the **explicit contract**
for what updates live, what drains and restarts only the affected entity, and what still needs a
client reload or a rolling restart — so "hot" is a documented, testable guarantee, not a hope.
Architecture: [../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) and
[../system/06-backend-architecture.md](../system/06-backend-architecture.md); components:
[../components/backend/plugin-host.md](../components/backend/plugin-host.md),
[../components/backend/plugin-spi.md](../components/backend/plugin-spi.md),
`../components/frontend/view-plugin-loader.md` (forthcoming, ADR-0021 follow-up);
metadata: [../system/07-metadata-schema.md](../system/07-metadata-schema.md).

## User stories

- As an **application author**, I publish a new Application Definition version and a new panel appears
  in running clients' menus with no client redeploy; when the change is additive, panels already open
  on an affected view pick it up live rather than showing a "reload" badge.
- As an **operator**, I add or reconfigure a data source (a new DB, a new topic, a changed endpoint)
  by publishing metadata; the affected source restarts on its own and no other source or session is
  disturbed.
- As an **operator**, I drop in an upgraded data-source plugin jar and activate it; in-flight
  subscriptions drain onto the new version and the old classloader is retired, with no adapter
  restart.
- As a **plugin author**, I ship a custom keyed-stream operator (e.g. a per-key running VWAP or a
  z-score against a running mean) that an application references in a virtual-table pipeline,
  hot-loaded like any plugin.
- As a **plugin author**, I ship a third-party panel type as an ES-module bundle that clients load at
  runtime from a metadata-referenced, content-hashed URL (self-hosted/proxied same-origin by default),
  without the framework being rebuilt.

## Functional behavior

### One lifecycle, two tiers

- G1. Every extension surface separates a **config tier** (declarative metadata/config) from a
  **code tier** (a plugin artifact). Both are taken through the same lifecycle and gated by the same
  ADR-0015 N±1 compatibility check and the same audit capture ([../system/10-observability-and-audit.md](../system/10-observability-and-audit.md)).
- G2. **No silent loss, no stall.** A live update never blocks the data-plane hot path (L3) and never
  drops the latest value of a key silently: it either drains in place or declares an explicit GAP and
  the client re-snapshots (L9/D4). A swap coordinates **within** a server instance (sessions are
  server-local, ADR-0002); cross-instance rollout stays the rolling-upgrade path (O1).
- G3. **Rolling restart is the always-available fallback.** Anything not yet hot, or a swap that
  fails its drain deadline, falls back to draining the one affected entity — or, in the limit, the
  instance (O1) — never a silent partial state.

### Surface 1 — panels and views (client)

- P1. **Config tier (hot).** On `METADATA_UPDATE`, the shell diffs the catalog: **additive** changes
  (new panels/tables/commands/menus, new optional config) are adopted live — menus and catalog update
  in place, and **open panels re-adopt** the additive parts of their *own* definition (e.g. a new
  column, a new action) without a reload. **Breaking** changes (removed/retyped columns, removed
  panels) badge affected open panels "reload panel"; they keep running against the prior version
  (served through the grace period, doc 07) until the user reloads. Additive re-adoption is a
  **client-side model diff** — it needs no server-side dual-version serving; the grace period /
  prior-version serving is the **breaking**-change affordance only.
- P2. **Code tier (Phase 3).** A `custom` view type may name a **bundle** — a metadata-referenced,
  **content-hashed** ES-module URL — loaded at runtime by **direct native dynamic `import(url)`** (no
  runtime import-map mutation; import maps, if any, are set once at shell load for shared-dep
  pinning). Bundles are **self-hosted / framework-proxied same-origin by default** (no CSP/CORS
  change); an external origin is an explicit opt-in that widens the doc-09 allowlist. Integrity is
  enforced on the **publish/proxy path** (provenance-verified and re-served — OQ11), since browser
  module SRI for `import()` is not reliable at the A4 floor. The bundle implements the versioned
  `PanelHostProps` contract and is negotiated against the client's contract major before mount; an
  incompatible or unreachable bundle falls back to the "unsupported view type" placeholder, never a
  broken panel. Compiled-in `customPanels` registration remains for first-party/offline apps. An
  **upgrade re-points the registry** so new panels use the new bundle; the retired module stays
  resident in the browser module map until the next page reload (client retirement is a registry
  re-point bounded by version count — not a memory reclaim like the server classloader unload, S2).
- P3. **Reload boundary.** A client only fully reloads for a client *binary* upgrade (content-hashed
  assets, user-scheduled, forced only for security — doc 11) or a contract-**major** bump it cannot
  satisfy. Definition and view-plugin changes do not force a page reload.

### Surface 2 — virtual tables (server)

- V1. **Config tier (hot).** New/changed virtual tables deploy by publishing metadata: the Metadata
  Service validates (schema compatibility, CEL type-check, cycle check) and the View Engine
  re-instantiates the changed table **on next demand** (reference-counted, torn down with linger) —
  the existing hot path.
- V2. **Code tier (`TRANSFORM`, Phase 3).** A pipeline stage `{ "op": "plugin", "plugin": "…" }`
  binds a plugin-supplied keyed-stream operator, hot-loaded on the plugin lifecycle (Surface 3). The
  operator may hold **bounded keyed state** (as `join`/`aggregate` do) but must be **deterministic
  given input order and free of wall-clock** (the doc-06 purity rule, enforced by the `TRANSFORM`
  TCK); time-based rolling windows wait for the Phase-2 wall-clock-window operators (doc 06). It is
  defined over the full `RecordDelta` model (Upsert/Patch/Delete/Clear, doc 06), including correct
  **retraction** on Delete/Clear — the TCK exercises corrections and deletes. It is metered and
  fault-isolated like any plugin; a failing transform degrades its virtual table (staleness), it never
  takes down the View Engine. The **declarative** operator set stays closed (R7) — this is the
  sanctioned escape hatch.

### Surface 3 — data sources and loaders (server)

- S1. **Config tier — runtime reconciliation (Phase 2).** The Plugin Host subscribes to metadata
  changes: an added `dataSources[]` entry **starts** a source, a removed entry **drains and stops**
  it, and a config-only change **hot-patches** the source when the plugin declares that key
  `patchable`, otherwise **stops → starts that one source**. Only the affected source is disturbed;
  peers and the host keep running (per-source fault isolation, ADR-0009 / doc 04). Standard loaders
  (JDBC, REST, Kafka, files) are added and reconfigured this way — configuration, not code.
- S2. **Code tier — hot plugin lifecycle (Phase 2/3).** A new or upgraded plugin jar is loaded into a
  fresh isolated child-first classloader; the new and retired versions run **side by side** during a
  drain; the registry swap is atomic; the retired classloader is quiesced and **unloaded** (closed,
  dereferenced, verified collectable). No adapter restart. SPI/contract version is negotiated at load
  (`SolisCode-SPI-Version`), and the artifact's provenance is verified per the OQ11 contract (until
  OQ11 lands, this slice is gated — see T1), before any class is touched. Drain runs the plugin's
  `stop()` **pin-prevention** contract — deregister JDBC drivers, clear plugin-registered
  `ThreadLocal`s, shut per-plugin caches — so the retired classloader is collectable (R13); plugins
  never own raw threads, so host-owned schedulers drain cleanly.
- S3. **Contained retirement (backstop, not just observability).** A classloader that, despite S2's
  pin prevention, does not become collectable within a deadline is abandoned, alarmed, and counted
  (`plugin.classloader.retire_failed`) — a leak is observable, never silent. Containment is a
  **circuit breaker**: after a small threshold of retire failures for a plugin the host **refuses
  further hot reloads** of it and directs the operator to a rolling restart (O1), so repeated failures
  cannot grow metaspace unbounded.

### Trust and authorization

- T1. **Unchanged trust model, provenance gated on OQ11.** Plugin artifacts (server jars, client
  bundles) are **operator-installed, trusted, never user-supplied**. Classloader/module isolation is
  **fault containment, not a security sandbox** (doc 09, ADR-0009). The **provenance/verification
  contract** (signature scheme, trust anchor, verify-at-load, reject+audit on failure) is **OQ11** —
  the load-bearing control for runtime code deploy. Until OQ11 is resolved, trust is **operator-vetted
  placement** as today and the **hot-*code* slices are gated on it** (tasks 35–37); the config-tier
  slices (source reconciliation, live panel re-adoption) do not depend on OQ11.
- T2. **Authorized, audited deploy.** Every load/activate/drain/unload/reconcile is an
  operator-authorized, authenticated action and an audit capture point (doc 10). Client bundles are
  **self-hosted / proxied same-origin by default** (no CSP change); an external origin is an opt-in
  that widens the doc-09 allowlist, with integrity enforced on the publish/proxy path and
  contract-major pinning at mount.

## Non-functional notes

- O4 (hot metadata publish — the config tier baseline). **O6** (hot code deploy without process
  restart), **O7** (runtime source reconfiguration), **O8** (live panel re-adoption of additive
  changes) — doc 03. L3 (no hot-path stall during a swap), L9/D4 (drain or explicit GAP, never silent
  loss), O1/O2 (rolling restart fallback; independent horizontal scaling). Q3 (this live-vs-restart
  contract is versioned and cross-version-tested). Q4 (deploy/reconcile actions audited). Q1/A2 (any
  loader/bundling dependency OSI-licensed). O6–O8 are measured via the **doc-10 hot-deploy catalog**
  (ADR-0021 follow-up): activation/reconcile latency, drain deadline, `plugin.classloader.retire_failed`,
  circuit-breaker trips, panel re-adoption count, and the load/activate/drain/unload/reconcile audit
  events.

## Metadata/config surface

- `dataSources[]` (doc 07): unchanged shape; the Plugin Host reconciles adds/removes/config changes
  at runtime, using the plugin descriptor's `patchable` config keys to decide hot-patch vs source
  restart.
- Virtual-table `pipeline` (doc 07) gains `{ "op": "plugin", "plugin": "<id>", "config": { … } }`
  for `TRANSFORM`-capability plugins; the declarative operators are unchanged and remain closed.
- A `custom` view (doc 07) may carry `bundle: { url, contractVersion, hosting }` where `url` is
  content-hashed and `hosting` is `self`/`proxied` (default, same-origin) or `external` (opt-in,
  widens the doc-09 allowlist); absent a bundle, `custom` resolves from the compiled-in registry as
  today.
- Versioning classification (doc 07 §Versioning) is extended to the code tier: contract/SPI
  major/minor drives adopt-live vs drain-restart vs reload, on the ADR-0015 N±1 rule.

## Out of scope

- A security **sandbox** for hot-loaded code (subprocess/WASM isolation) — trust stays operator-vetted
  (T1); sandboxing is a tracked open question, not part of this goal.
- User-supplied or self-service plugin/bundle upload — deployment is an operator action.
- Cross-instance "continuous" hot swap without any client-visible seam — coordination is per instance
  (ADR-0002); the cross-instance path is the rolling upgrade (O1), with explicit GAP/resume.
- Hot-swapping framework **core** (protocol codec, conflation engine) — those version with the binary
  under ADR-0015, not this plugin lifecycle.
