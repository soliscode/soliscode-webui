# ADR-0021 — Dynamic loadability and hot deployment across all extension surfaces

**Status**: Proposed
**Date**: 2026-07-11

## Context

The framework's core promise is that a running system is reconfigured without redeploying it.
Metadata-driven Application Definitions already deliver on this for *declarative* content: publish a
new version and connected clients adopt additive changes live via `METADATA_UPDATE` (O4, exec
summary, [metadata-service.md](../components/backend/metadata-service.md)) — new panels/tables/
commands appear without a client redeploy, and the View Engine re-instantiates changed virtual
tables on next demand. But the three *code* extension surfaces stop short of hot deployment, and
each has a different loading story:

1. **Server data-source plugins.** Discovered once at startup — `PluginHost.loadPlugins(dir)` is a
   one-shot scan and classloader **unload/reload while sources are live** is explicitly deferred
   ("lands with the host-lifecycle slice; today this is a one-shot load at startup",
   `DefaultPluginHost`). Runtime source reconciliation is already *named as intent* —
   [metadata-service.md](../components/backend/metadata-service.md) says activation notifies
   `MetadataChangeListener`s and "Plugin Host reconciles sources" — but it is **not yet realized**:
   the host is not wired as a listener and the adapter starts its sources once at
   `ApplicationReadyEvent`. Adding a plugin jar, upgrading one, or changing a source's config
   therefore requires an adapter restart today. ADR-0021 makes that reconciliation concrete (semantics
   below) rather than aspirational.
2. **Virtual-table operators.** A **closed** set — filter/project/derive/join/aggregate/union (R7,
   [06-backend-architecture](../system/06-backend-architecture.md)). Novel transform logic needs
   code and a rebuild; the only escape hatch is a plugin-computed *source* table, which is itself a
   startup-loaded data-source plugin.
3. **Client view/panel plugins.** View types are a fixed build-time set; `custom` resolves from a
   **compiled-in** registration map; remote bundles and their loading mechanism are Phase 3 and
   undecided (OQ9). Separately, when metadata changes, only the catalog/menus update live —
   **already-open panels keep their old model** until a user "reload panel", so a panel's *own*
   definition does not update live.

We want "as dynamically loadable and updatable as possible" to be an **explicit, first-class design
goal**, designed to a common lifecycle across all three surfaces, rather than an emergent property
that differs per surface. The target end-state includes hot deployment of new **code**, not only new
metadata.

Forces: L3/L9/O1 (no data-plane stalls; recovery within one reconnect/resume cycle) bound how a swap
may drain; ADR-0002 makes sessions server-local (a swap coordinates within an instance, not across
them); ADR-0015 N±1 versioning governs what may change under a live client/plugin; the plugin trust
boundary is **operator-installed, trusted code, isolated for fault containment, not sandboxed** (doc
09, ADR-0009) — hot deployment must not silently relax it; A2/Q1 keep any new dependency
OSI-licensed; A4 bounds client-side mechanisms to the evergreen browser floor.

## Decision

Adopt **dynamic loadability and hot deployment (G-DYN)** as a cross-cutting goal, and design all
three extension surfaces to one lifecycle so each is updatable at runtime. Nothing is startup-only
*by design*; startup-load is an interim implementation state that the lifecycle supersedes, with a
rolling restart as the always-available fallback (O1).

1. **Two tiers, one lifecycle.** Every surface separates a **config tier** (metadata/config — hot
   today) from a **code tier** (a plugin artifact — hot as the target). Both flow through one
   lifecycle — **discover → validate → version → activate → drain → retire** — with the same ADR-0015
   N±1 compatibility gate and the same audit capture (doc 10). A live update never stalls the data
   plane (L3) and never loses data silently (drain, or explicit GAP + re-snapshot, L9/D4).

2. **Client — dynamic view plugins + live panel re-adoption.**
   - Resolve **OQ9**: third-party view types load from **metadata-referenced ES-module bundles** by
     **native dynamic `import()` of a content-hashed absolute URL**, *not* Webpack Module Federation
     and *not* runtime import-map mutation — this keeps the Vite/ESM-lib toolchain (doc 12), adds no
     bundler coupling, and avoids the single-/pre-module import-map limitation that is tight at the A4
     floor (import maps, if used at all, are established **once at shell load** for shared-dependency
     pinning, before any bundle imports; they are not mutated per discovered bundle). Bundles are
     **self-hosted / framework-proxied by default** (same-origin — no CSP/CORS/`connect-src`
     expansion); an external bundle origin is an explicit opt-in that widens the doc-09 allowlist.
     Integrity is enforced on the **self-host/proxy publish path** (the framework verifies provenance —
     §4 / OQ11 — and re-serves the artifact), because browser subresource-integrity for dynamically
     `import()`ed modules is not generally available at the A4 floor. Each bundle implements the
     **versioned component contract** (`PanelHostProps`, the same one `customPanels` already compiles
     against); a runtime **view-type registry** replaces the compiled-in-only map (compiled-in
     registration remains for first-party/offline apps), and the bundle is negotiated against the
     client's contract major before mount.
   - **Open panels re-adopt** compatible (additive) definition changes live, not just the catalog;
     breaking changes keep the "reload panel" affordance. This closes the "adopt without reload" gap
     for a panel's *own* definition. (A view *bundle* upgrade re-points the registry so new panels use
     the new code; the retired module stays resident in the browser module map until the next page
     reload — client "retirement" is a registry re-point, bounded by version count, not a memory
     reclaim like the server classloader unload below.)

3. **Server — hot plugin lifecycle (data-source and transform).**
   - The **Plugin Host** gains a real lifecycle: load a new/updated plugin jar into a fresh isolated
     child-first classloader, run new and retired versions **side by side** during a drain, quiesce
     and **unload** the retired classloader (close, dereference, verify it is collectable), all
     without a process restart. Registry swaps are atomic; in-flight subscriptions/commands drain
     within L9/O1, or the affected source declares GAP and clients re-snapshot (D4).
   - The Plugin Host subscribes to `MetadataChangeListener` so `dataSources[]` changes **reconcile**
     at runtime: added sources start, removed sources drain and stop, and a config-only change
     hot-patches the source when the plugin declares that key patchable, else stops→starts **that one
     source** (never the host, never its peers — per-source fault isolation, ADR-0009 / doc 04).
   - **Custom operator plugins**: a new SPI capability **`TRANSFORM`** lets a plugin contribute a
     keyed-stream operator usable in a virtual-table pipeline as `{ "op": "plugin", "plugin": … }`,
     hot-loaded on the same lifecycle. This is the code escape hatch for R7 — it keeps the
     *declarative* operator set closed while giving novel logic a hot, typed, fault-isolated path.
     A `TRANSFORM` operator may hold **bounded keyed state** (as `join`/`aggregate` do) but must be
     **deterministic given input order and free of wall-clock** — the doc-06 purity rule, enforced by
     the `TRANSFORM` TCK; wall-clock-window transforms wait for the Phase-2 wall-clock-window
     operators (doc 06). It is defined over the full `RecordDelta` model (Upsert/Patch/Delete/Clear,
     doc 06) — including correct **retraction** on Delete/Clear — which the TCK exercises. Flagship
     examples are per-key incremental measures (running VWAP, a z-score against a running mean), not
     time-based rolling windows.

4. **Trust, security, and safe retirement.** Hot deployment does **not** relax the trust model:
   plugin artifacts stay **operator-installed, trusted, and not user-supplied**; classloader isolation
   remains *fault containment, not a sandbox* (doc 09, ADR-0009). Hot deploy *adds*: an authenticated,
   operator-authorized deploy action; SPI/contract **version negotiation at load** (reject an
   incompatible artifact before any class is touched, per the existing `SolisCode-SPI-Version`
   policy); and a **provenance/verification contract** whose scheme and trust anchor are **OQ11** —
   the load-bearing control for runtime code deploy (R14). Until OQ11 is resolved, trust is
   **operator-vetted placement** as today, and **the hot-*code* slices (tasks 35–37) are gated on
   OQ11** — the config-tier slices (source reconciliation, live panel re-adoption) do not depend on
   it. Plus **mandatory audit** of every load/activate/drain/unload/reconcile (doc 10, whose metric +
   audit-event catalog this ADR extends). Retirement is **contained, not merely observed**: a
   classloader that fails to become collectable within a deadline is abandoned, alarmed, and counted;
   after a small threshold of retire failures for a plugin the host **trips a circuit breaker** —
   further hot reloads of that plugin are refused and the operator is directed to a rolling restart
   (O1) — so repeated failures cannot grow metaspace unbounded. Client bundles are **self-hosted /
   proxied same-origin by default** (no CSP change; §2); an external bundle origin is an explicit
   opt-in that widens the doc-09 `script-src`/`connect-src` allowlist, with integrity enforced on the
   publish/proxy path (§2), and contract-major pinning at mount.

5. **Explicit "what is live" contract.** A companion spec,
   [dynamic-loading.md](../features/dynamic-loading.md), states per surface exactly what updates
   live, what drains-and-restarts only the affected entity, and what still needs a client reload or a
   rolling restart. "Hot" is then a documented, testable guarantee (Q3): anything that cannot be hot
   is either a listed exception or a defect against this contract.

6. **Phasing (doc 14).** The goal is stated now; delivery is sequenced smallest-delta first:
   (a) runtime **source reconciliation** + config hot-patch, and **live panel re-adoption** — both
   ride existing pipes; (b) the **hot classloader lifecycle** (load/drain/unload) for data-source
   plugins; (c) the **`TRANSFORM`** capability and the **client dynamic-bundle loader**. MVP keeps
   startup-load + rolling restart as the fallback the lifecycle later supersedes.

## Alternatives considered

- **Leave hot deployment emergent, per-surface.** Rejected: the three surfaces already loaded three
  different ways and would keep drifting; one lifecycle + one explicit contract is what makes the
  guarantee testable (Q3) and keeps the trust story uniform.
- **Webpack Module Federation for client plugins (the original Phase-3 sketch).** Rejected as the
  *mechanism*: it couples the client build to Webpack and fights the Vite/ESM-lib model (doc 12).
  Native dynamic `import()` of a content-hashed URL + a versioned contract deliver the same
  runtime-plugin capability inside the existing toolchain and browser floor (A4), with **no runtime
  import-map mutation** (which is unreliable at the floor — some engines process only a single,
  pre-module import map; import maps, if used, are established once at shell load for shared-dep
  pinning). Revisit only if the direct-`import()` loader path proves insufficient across the A4
  engines.
- **Open the declarative virtual-table operator set instead of a `TRANSFORM` plugin.** Rejected
  (R7): growing metadata toward a general query engine is the failure mode we guard against; a code
  capability keeps the declarative set closed while giving a hot escape hatch.
- **Restart-to-deploy — treat rolling restart as the deployment mechanism.** Rejected as the
  *target* but kept as the fallback: O1/O2 already provide rolling upgrades, but draining a whole
  instance to change one loader or one source is exactly the friction G-DYN removes.
- **Sandbox hot-loaded code (true security isolation).** Rejected as a precondition: consistent with
  doc 09 / ADR-0009, plugins are trusted operator artifacts. A real sandbox (Java's SecurityManager
  is gone; the options are subprocess or WASM isolation) is a large, separable effort tracked as an
  open question — not a gate on hot-deploying *trusted* code.

## Consequences

- **Positive**: one testable "runtime updatable" story spanning metadata, sources, transforms, and
  view plugins; the closed operator set (R7) gains a hot code escape without becoming a query engine;
  open panels update live (closing the exec-summary "adopt without reload" gap for a panel's own
  definition); OQ9 resolved; the trust boundary stays explicit and uniform across hot code paths.
- **Negative / cost**: the classloader lifecycle (drain → unload → verify-collectable) is the hard
  part and the main new risk (leaks/pinning under repeated hot reload); a versioned client component
  contract + bundle loader + runtime registry; the Plugin Host becomes a `MetadataChangeListener`
  with reconciliation and per-source drain logic; a new `TRANSFORM` capability + TCK in the SPI; a
  provenance/signing mechanism and its operator UX; more audit surface.
- **Relationship to other ADRs**: extends the plugin model of **ADR-0009** (adds `TRANSFORM`, a real
  host lifecycle, and reconciliation) and honours its trust boundary; reuses **ADR-0015** N±1
  compatibility for the plugin SPI *and* the client component contract; respects **ADR-0002**
  (server-local sessions — swaps coordinate within an instance) and **ADR-0018** (panels/views —
  the registry resolves `custom` types). Supersedes nothing.
- **Follow-up obligations on acceptance**:
  1. New feature spec [dynamic-loading.md](../features/dynamic-loading.md) (the per-surface live-vs-
     restart contract; already added with this ADR).
  2. Rewrite [plugin-host.md](../components/backend/plugin-host.md) (load/drain/unload lifecycle,
     metadata reconciliation, `TRANSFORM` hosting, metered classloader retirement) and
     [plugin-spi.md](../components/backend/plugin-spi.md) (`TRANSFORM` capability with its
     bounded-keyed-state/determinism contract + TCK, patchable-config descriptor, contract/version
     negotiation at load). The `stop()`/drain contract must specify **pin prevention** — deregister
     JDBC drivers, clear plugin-registered `ThreadLocal`s, shut per-plugin caches (R13) — so metered
     retirement is the backstop, not the only defense.
  3. Add a client `components/frontend/view-plugin-loader.md` (forthcoming) — runtime view-type
     registry, direct dynamic `import()` of content-hashed self-hosted URLs (no runtime import-map
     mutation), publish-path integrity, contract-major pinning, client registry re-point vs server
     unload — and update [app-shell.md](../components/frontend/app-shell.md) / doc 05 (live panel
     re-adoption) and [metadata-service.md](../components/backend/metadata-service.md) (make the
     already-named "Plugin Host reconciles sources" concrete: patchable-vs-restart, drain, isolation).
  4. Extend [07-metadata-schema](../system/07-metadata-schema.md): `dataSources[]` patchable-config
     hints, the `{ "op": "plugin" }` pipeline operator, a `custom`-view `bundle` ref (content-hashed
     url + contract version + hosting/provenance mode), and the live-vs-reload classification.
  5. Add NFRs to [03-nfr-and-slos](../system/03-nfr-and-slos.md) (O6 hot code deploy without restart;
     O7 runtime source reconfiguration; O8 live panel re-adoption; contained classloader retirement)
     with their measurement methods, and extend the
     [10-observability-and-audit](../system/10-observability-and-audit.md) metric + audit-event catalog
     (activation/reconcile latency, drain deadline, `plugin.classloader.retire_failed`, circuit-breaker
     trips, panel re-adoption, load/activate/drain/unload audit events) so O6–O8 satisfy doc 03's
     measurement contract; and specify in [09-security](../system/09-security.md) how the
     self-hosted-/proxied-by-default bundle posture (no CSP change) and any opt-in external origin
     reconcile with the strict-CSP, `connect-src`-pinned stance, and where server-artifact provenance
     is verified (OQ11).
  6. Resolve **OQ9**, update **R7**, add the classloader-retirement-leak (**R13**) and
     hot-code-blast-radius (**R14**) risks, and open **OQ11** (the provenance/verification contract),
     in [15-open-questions-and-risks](../system/15-open-questions-and-risks.md); sequence the phased
     slices in [14-implementation-plan](../system/14-implementation-plan.md); pull the view-plugin SDK
     and hot lifecycle out of the Phase-2/3 backlog into scoped milestones in
     [02-scope-and-phases](../system/02-scope-and-phases.md).
  7. Add the row to the [executive-summary decision table](../system/01-executive-summary.md) and the
     [ADR index](README.md). A Codex review of this ADR is owed (per project review workflow).
