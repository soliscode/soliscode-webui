# 14 — Implementation Plan

Sequenced for a solo developer driving AI-assisted implementation (A10): vertical slices that
keep the system demonstrable at every milestone, with executable acceptance criteria (the test
suites of doc 13 grow alongside). No calendar estimates; order and dependencies only.
Milestones M0–M8; each lists tasks with acceptance criteria (AC).

## M0 — Repo and walking skeleton

1. Monorepo scaffold per doc 12 (parent POM, pnpm workspaces, turbo, CI skeleton, license
   check). **AC**: `mvn verify` and `pnpm build` green in CI from a clean clone.
2. Protocol bootstrap: `swp.proto` (HELLO/WELCOME/PING/PONG/ERROR only), buf codegen wired into
   both builds. **AC**: codec round-trip tests pass in Java and TS from the same test vectors.
3. Walking skeleton: `webui-monolith-app` accepts a WebSocket, completes HELLO/WELCOME (auth
   stubbed), heartbeats; minimal web page connects via SharedWorker and shows connection state.
   **AC**: Playwright test connects two windows sharing one socket.

## M1 — Data path vertical slice (the riskiest path, first)

4. Record model + in-proc transport + simulator plugin (subscribe capability). **AC**: transport
   contract suite passes on in-proc.
5. View engine v1: materialized source table, client filter, sort, viewport windowing (no
   virtual tables yet). **AC**: property tests (view = batch recompute) pass.
6. Conflation scheduler + priority lanes + bounded writer. **AC**: property test "latest value
   per key always delivered"; lane preemption test (ack beats full data queue).
7. Protocol: SUBSCRIBE/SNAPSHOT/DELTA/VIEWPORT/UNSUBSCRIBE/TABLE_STATUS. Client: connection
   layer + PanelStore + rAF flush.
8. Grid v1: virtualized read-only grid, imperative cell updates, change flashing, server sort.
   **AC**: dev-harness page renders simulator table at 10k rows / 5k updates/sec with stable
   60 fps scroll and < 25% core CPU (R2 spot check, measured in Playwright/CDP).

**Milestone gate**: spike-validation of the architecture — measured freshness through the
monolith path < 50 ms p95 at 50k/sec simulator rate (leaves budget for bus + scale per doc 03).

## M2 — Sessions, resume, security

9. OIDC integration (Keycloak compose service), token validation, TOKEN_REFRESH, login/logout
   UX, SharedWorker token custody. **AC**: security integration suite (login/refresh/expiry).
10. Session manager: resume buffers, RESUME/RESUMED/GAP, client re-snapshot flow, stale
    indicators. **AC**: kill-and-resume E2E < 1 s (L9); buffer-overflow gap test.
11. RBAC: roles from claims, requiredRoles enforcement on subscribe. Rate/resource limits.
    **AC**: authz matrix test green.

## M3 — Metadata and app shell

12. Metadata model + JSON Schema + validation (refs, types, CEL type-check); MetadataRepository;
    METADATA_GET/METADATA. **AC**: invalid-definition corpus rejected with precise errors.
13. App shell: load definition, menus, panel catalog, open panels in Dockview;
    workspace save/restore (WS_* messages, repository). **AC**: L7/L8 measured on example
    workspace; Playwright workspace round-trip.
14. METADATA_UPDATE push + live adoption of additive changes. **AC**: publish new view → appears
    in running client's menu without reload.

## M4 — Two-tier and virtual tables

15. Kafka transport implementation; adapter app + plugin host; sequence/gap detection across the
    bus; snapshot service. **AC**: transport contract suite passes on Kafka; adapter kill-over
    test shows stale→recover.
16. Virtual tables: filter/project/derive/join/aggregate operators, runtime instantiation from
    metadata, sharing + refcounting. **AC**: operator property tests; position-summary example
    (doc 07) live end-to-end.
17. SQL, REST, Kafka-consumer plugins via TCK. **AC**: TCK + per-plugin Testcontainers suites.

## M5 — Commands, forms, notifications

18. Command router + lifecycle + idempotency + audit; COMMAND/ACK/RESULT/REJECT/TIMEOUT;
    simulator command capability. **AC**: L4/L5 measured in monolith; timeout and unknown-outcome
    paths tested.
19. Forms engine from command/params metadata; command tracker UX (inline lifecycle states).
    **AC**: order-entry Playwright flow with reject (field errors) and fill.
20. Notifications + sounds + notification panel; NOTIFICATION fan-out service. **AC**: toast
    rate-limit/overflow grouping test; sound mapping settings test.

## M6 — Component completeness

21. Grid v2: editing, column groups, hierarchical rows (server tree + SUBSCRIBE_UPDATE expand),
    search, user filters, column persistence in view state.
22. Charts: ECharts wrapper with streaming buffers + downsampling; line/bar/area/candlestick (candlestick since moved to the finance panel pack, #274, ADR-0045 D9);
    chart view metadata binding.
23. Theming + settings framework (ADR-0017): color tokens (seeds→semantic→component; refined to a two-tier-editable palette by ADR-0020)
    via CSS `var()` chains with seed→ramp generation (OKLCH) and concrete resolution for AntD/
    ECharts/contrast; density axis; single-mode themes + app `defaultThemes` light/dark for OS
    sync; settings registry, cascade, global dialog, panel menus. **AC**: Playwright visual matrix;
    settings cascade unit tests; tier-resolution + cycle-rejection + semantic-tier contrast tests.
24. Client telemetry + ACTION_LOG audit capture; audit SQL sink; observability dashboards and
    alert rules checked into `deploy/observability`. **AC**: SLO dashboard shows live data from a
    load-model smoke run.
31. **User-owned themes** (ADR-0017): `ThemeRepository` over standard SQL keyed `(userId, appId)`
    via the `WS_*` resource family; theme editor UI in `@soliscode/settings` (create/copy/edit/
    save/delete, owner-only) feeding `@soliscode/theme`'s engine through the injected `ThemeStore`.
    **AC**: H2+PostgreSQL repository contract tests; owner-only enforcement test; Playwright
    copy-built-in → edit seed → save → live-switch.
32. **Panel linking** (ADR-0016): client-only context-channel bus core in `@soliscode/connection`
    (worker, per-type retention, echo/loop suppression, cross-window fan-out); `SelectionApi` on
    the panel host; metadata `linking` emit/consume + `contextTypes[]`; consume reactions as
    non-persistent overlays in `@soliscode/data`; link controls in the panel header, indicator in
    `@soliscode/layout`;
    emit wiring in `@soliscode/app-shell`. **AC**: cross-window Playwright (user-select in one
    window → linked panel re-points), loop-suppression property test, overlay clear-on-unlink.

> Tasks 31–32 are M6 additions (2026-06-14) for the panel-linking and hierarchical/user-owned
> theming features (ADR-0016/0017); task 23 above is expanded accordingly. Numbered past 30 so the
> original 1–30 ↔ issue numbering stays stable.

### Dynamic loadability (ADR-0021, added 2026-07-11)

Sequenced smallest-delta first, each its own change; hot-code slices (35–37) are the Phase-2/3 pull-forward
per [doc 02](02-scope-and-phases.md) and are **gated on OQ11** (the provenance/verification contract —
doc 15); the config-tier slices (33–34) are not. MVP keeps startup-load + rolling restart as the
fallback these supersede.

33. **Live panel re-adoption** (O8): on additive `METADATA_UPDATE`, already-open panels adopt the
    additive delta of their own definition (new column/action/config) instead of badging "reload".
    **AC**: Playwright — publish an added column → open watchlist panel shows it without reload;
    breaking change still badges.
34. **Runtime source reconciliation** (O7): Plugin Host as a `MetadataChangeListener`; add/remove/
    config-change of a `dataSources[]` entry starts/drains-stops/hot-patches-or-restarts that one
    source; `patchable` config keys in the plugin descriptor. **AC**: reconcile test — add a source
    live, change a patchable key live, remove a source live; peers + host undisturbed (per-source
    fault isolation, ADR-0009).
35. **Hot data-source plugin lifecycle** (O6): load a new/upgraded jar into a fresh isolated
    classloader, run side by side during drain, unload the retired classloader with metered
    retirement (`plugin.classloader.retire_failed`). **AC**: upgrade-under-load with no adapter
    restart; classloader-leak soak test (R13) green before this supersedes startup-load.
36. **`TRANSFORM` capability** (Phase 3): SPI capability + `{ "op": "plugin" }` pipeline stage + TCK
    (bounded keyed state, order-determinism, no wall-clock, fault isolation, metering). **AC**: a
    sample per-key running-VWAP transform runs in a virtual-table pipeline, hot-loaded; failure
    degrades only its table; the TCK rejects a wall-clock-dependent operator.
37. **Client dynamic view-plugin loader** (Phase 3): runtime view-type registry, direct dynamic
    `import()` of a content-hashed self-hosted URL (no runtime import-map mutation),
    component-contract-major negotiation, registry re-point on upgrade, placeholder fallback. **AC**:
    Playwright — a metadata-referenced bundle mounts a `custom` panel; a contract-major mismatch and
    an unreachable bundle both fall back to the placeholder, not a broken panel.

## M7 — Example app and SLO validation

25. Market app: metadata definition (watchlist, blotter with hierarchy, chart, order entry,
    **panel linking** — watchlist selection re-points the chart + blotter linked to it, task 32),
    simulator scenario configs. **AC**: full Playwright functional suite on the example app.
26. Load generator scenarios (doc 13 load model); staging compose deployment; nightly perf
    pipeline with SLO assertions. **AC**: all doc-03 SLOs pass on the standard run, including
    overload degradation phases (D1–D4).
27. Rolling-upgrade drill: scripted drain/upgrade under load. **AC**: O1 demonstrated; cross-
    version protocol matrix green.

## M8 — First public release

The first public release is an **alpha**, `0.1.N`; 1.0 is a later decision, the user's (ADR-0056 D7).
The scope of the first public release (goals, panel catalog, panel packs, publishing, blockers)
is [16-first-public-release.md](16-first-public-release.md) and ADR-0045; its slices are the
issues under #270.

28. Hardening: fuzzing pass, ZAP baseline, dependency/license audit clean, soak run.
29. Docs: operator guide, plugin-author guide, application-author (metadata) guide.
30. Release pipeline: images, charts, artifacts, tagged `v0.1.N`. **AC**: MVP acceptance gate
    (doc 02) signed off.

## Cross-cutting working rules

- Every milestone keeps `webui-monolith-app` + dev-harness demonstrable; broken-main is not
  acceptable (solo + agents depend on fast verification).
- SLO-relevant code lands with its measurement (metric + perf assertion) in the same change.
- ADR for any deviation from this design before implementing the deviation.

## Phase 2/3 backlog

Tracked in GitHub issues, after the first public release (doc 02): Monaco editors, more plugins and chart types,
admin UI, ClickHouse audit sink, Electron/OpenFin containers, entitlements, and the ADR-0021
dynamic-loadability code-tier slices (tasks 34–37: runtime source reconciliation, hot plugin
lifecycle, `TRANSFORM` operators, client view-plugin loader).
