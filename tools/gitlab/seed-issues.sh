#!/usr/bin/env bash
# One-shot seeding of GitLab milestones, labels, and issues from
# docs/design/system/14-implementation-plan.md (tasks 1-30) and
# docs/design/system/15-open-questions-and-risks.md (OQ1-OQ9).
# Requires: glab authenticated against gitlab.com/soliscode/soliscode-webui.
set -euo pipefail

PROJECT="soliscode%2Fsoliscode-webui"

echo "== milestones =="
for m in \
  "M0 — Repo and walking skeleton" \
  "M1 — Data path vertical slice" \
  "M2 — Sessions, resume, security" \
  "M3 — Metadata and app shell" \
  "M4 — Two-tier and virtual tables" \
  "M5 — Commands, forms, notifications" \
  "M6 — Component completeness" \
  "M7 — Example app and SLO validation" \
  "M8 — Release 1.0"; do
  glab api "projects/$PROJECT/milestones" -f title="$m" >/dev/null 2>&1 || echo "  (exists) $m"
  echo "  $m"
done

echo "== labels =="
while IFS='|' read -r name color; do
  glab label create -n "$name" -c "$color" >/dev/null 2>&1 || echo "  (exists) $name"
  echo "  $name"
done <<'EOF'
server|#1f77b4
client|#2ca02c
protocol|#9467bd
ci|#8c564b
perf|#ff7f0e
open-question|#d62728
EOF

issue() { # issue <milestone> <labels> <title> <body>
  glab issue create -t "$3" -d "$4" -m "$1" -l "$2" --yes | tail -1
}

echo "== M0 =="
issue "M0 — Repo and walking skeleton" "ci" \
  "M0.2 Protocol bootstrap: swp.proto + buf codegen in both builds" \
  "frame.proto with HELLO/WELCOME/PING/PONG/ERROR only; buf codegen wired into Maven and pnpm.

**AC**
- [ ] codec round-trip tests pass in Java and TS from the same test vectors

Refs: doc 14 §M0; docs/design/modules/protocol.md"
issue "M0 — Repo and walking skeleton" "server,client" \
  "M0.3 Walking skeleton: monolith HELLO/WELCOME + SharedWorker client" \
  "webui-monolith-app accepts a WebSocket, completes HELLO/WELCOME (auth stubbed), heartbeats; minimal page connects via SharedWorker and shows connection state.

**AC**
- [ ] Playwright test connects two windows sharing one socket

Refs: doc 14 §M0"

echo "== M1 =="
issue "M1 — Data path vertical slice" "server" \
  "M1.4 Record model + in-proc transport + simulator plugin" \
  "Record model (webui-common), in-proc transport, simulator plugin (subscribe capability).

**AC**
- [ ] transport contract suite passes on in-proc

Refs: doc 14 §M1; doc 06 §Record model; transport-spi.md"
issue "M1 — Data path vertical slice" "server" \
  "M1.5 View engine v1: materialized table, filter, sort, viewport" \
  "Materialized source table, client filter, sort, viewport windowing (no virtual tables yet).

**AC**
- [ ] property tests (view = batch recompute) pass

Refs: doc 14 §M1; doc 06 §View evaluation; view-engine.md"
issue "M1 — Data path vertical slice" "server" \
  "M1.6 Conflation scheduler + priority lanes + bounded writer" \
  "Keyed last-value conflation, strict priority lanes, bounded writer (ADR-0014).

**AC**
- [ ] property test: latest value per key always delivered
- [ ] lane preemption test: ack beats full data queue

Refs: doc 14 §M1; conflation-scheduler.md; gateway.md"
issue "M1 — Data path vertical slice" "protocol,client" \
  "M1.7 Subscription protocol + client connection layer + PanelStore" \
  "SUBSCRIBE/SNAPSHOT/DELTA/VIEWPORT/UNSUBSCRIBE/TABLE_STATUS; client connection layer + PanelStore + rAF flush.

**AC**
- [ ] codec/state vectors for all new messages (doc 14 task 7 + protocol.md vector rules)

Refs: doc 14 §M1; doc 08; connection.md; data-layer.md"
issue "M1 — Data path vertical slice" "client,perf" \
  "M1.8 Grid v1: virtualized read-only grid with imperative updates" \
  "Virtualized read-only grid, imperative cell updates, change flashing, server sort.

**AC**
- [ ] dev-harness renders simulator table at 10k rows / 5k updates/sec with stable 60 fps scroll and < 25% core CPU (R2 spot check, Playwright/CDP)

Refs: doc 14 §M1; grid.md; ADR-0006"
issue "M1 — Data path vertical slice" "perf" \
  "M1.GATE Spike validation: monolith freshness < 50 ms p95 at 50k/sec" \
  "Milestone gate — measured freshness through the monolith path.

**AC**
- [ ] freshness < 50 ms p95 at 50k/sec simulator rate (leaves budget for bus + scale per doc 03)

Refs: doc 14 §M1 gate; risk R2"

echo "== M2 =="
issue "M2 — Sessions, resume, security" "server,client" \
  "M2.9 OIDC integration: Keycloak, token validation, TOKEN_REFRESH, login/logout UX" \
  "Keycloak compose service, token validation, TOKEN_REFRESH, login/logout UX, SharedWorker token custody (worker-side PKCE exchange per doc 09).

**AC**
- [ ] security integration suite (login/refresh/expiry) green

Refs: doc 14 §M2; doc 09; authentication-ux.md; ADR-0011"
issue "M2 — Sessions, resume, security" "server" \
  "M2.10 Session manager: resume buffers, RESUME/RESUMED/GAP, stale indicators" \
  "Resume buffers, RESUME/RESUMED/GAP, client re-snapshot flow, stale indicators.

**AC**
- [ ] kill-and-resume E2E < 1 s (L9)
- [ ] buffer-overflow gap test

Refs: doc 14 §M2; session-manager.md"
issue "M2 — Sessions, resume, security" "server" \
  "M2.11 RBAC: roles from claims, requiredRoles on subscribe, rate limits" \
  "Roles from claims, requiredRoles enforcement on subscribe, rate/resource limits.

**AC**
- [ ] authz matrix test green

Refs: doc 14 §M2; doc 09"

echo "== M3 =="
issue "M3 — Metadata and app shell" "server" \
  "M3.12 Metadata model + validation + METADATA_GET" \
  "Metadata model + JSON Schema + validation (refs, types, CEL type-check); MetadataRepository; METADATA_GET/METADATA.

**AC**
- [ ] invalid-definition corpus rejected with precise errors

Refs: doc 14 §M3; doc 07; metadata-service.md"
issue "M3 — Metadata and app shell" "client" \
  "M3.13 App shell: definition load, menus, catalog, Dockview, workspaces" \
  "Load definition, menus, view catalog, open table views in Dockview panels; workspace save/restore (WS_*, repository).

**AC**
- [ ] L7/L8 measured on example workspace
- [ ] Playwright workspace round-trip

Refs: doc 14 §M3; app-shell.md; layout-manager.md; ADR-0008"
issue "M3 — Metadata and app shell" "server,client" \
  "M3.14 METADATA_UPDATE push + live adoption of additive changes" \
  "Push new versions; live adoption of additive changes.

**AC**
- [ ] publish new view → appears in running client's menu without reload

Refs: doc 14 §M3; doc 07; O4"

echo "== M4 =="
issue "M4 — Two-tier and virtual tables" "server" \
  "M4.15 Kafka transport + adapter app + plugin host + snapshots" \
  "Kafka transport implementation; adapter app + plugin host; sequence/gap detection across the bus; snapshot service.

**AC**
- [ ] transport contract suite passes on Kafka
- [ ] adapter kill-over test shows stale→recover

Refs: doc 14 §M4; transport-spi.md; plugin-host.md; ADR-0003"
issue "M4 — Two-tier and virtual tables" "server" \
  "M4.16 Virtual tables: operators, runtime instantiation, sharing" \
  "filter/project/derive/join/aggregate operators, runtime instantiation from metadata, sharing + refcounting.

**AC**
- [ ] operator property tests
- [ ] position-summary example (doc 07) live end-to-end

Refs: doc 14 §M4; doc 06 §Virtual table model"
issue "M4 — Two-tier and virtual tables" "server" \
  "M4.17 SQL, REST, Kafka-consumer plugins via TCK" \
  "Three MVP plugins implemented against the plugin TCK.

**AC**
- [ ] TCK + per-plugin Testcontainers suites green

Refs: doc 14 §M4; plugin-spi.md; ADR-0009"

echo "== M5 =="
issue "M5 — Commands, forms, notifications" "server" \
  "M5.18 Command router: lifecycle, idempotency, audit" \
  "COMMAND/ACK/RESULT/REJECT/TIMEOUT; simulator command capability.

**AC**
- [ ] L4/L5 measured in monolith
- [ ] timeout and unknown-outcome paths tested

Refs: doc 14 §M5; command-router.md; R12"
issue "M5 — Commands, forms, notifications" "client" \
  "M5.19 Forms engine + command tracker UX" \
  "Forms engine from command/params metadata; command tracker UX (inline lifecycle states).

**AC**
- [ ] order-entry Playwright flow with reject (field errors) and fill

Refs: doc 14 §M5; forms-engine.md; features/forms.md"
issue "M5 — Commands, forms, notifications" "server,client" \
  "M5.20 Notifications + sounds + notification panel + fan-out" \
  "Notifications, sounds, notification panel; NOTIFICATION fan-out service.

**AC**
- [ ] toast rate-limit/overflow grouping test
- [ ] sound mapping settings test

Refs: doc 14 §M5; notification-center.md; notification-service.md"

echo "== M6 =="
issue "M6 — Component completeness" "client" \
  "M6.21 Grid v2: editing, groups, trees, search, persistence" \
  "Editing, column groups, hierarchical rows (server tree + SUBSCRIBE_UPDATE expand), search, user filters, column persistence in view state.

Refs: doc 14 §M6; grid.md; features/tables.md"
issue "M6 — Component completeness" "client" \
  "M6.22 Charts: streaming buffers, downsampling, metadata binding" \
  "ECharts wrapper with streaming buffers + downsampling; line/bar/area/candlestick; chart view metadata binding.

Refs: doc 14 §M6; charts.md; ADR-0007"
issue "M6 — Component completeness" "client" \
  "M6.23 Theming (color × density) + settings framework" \
  "Two-axis theming with AntD bridge; settings registry, cascade, global dialog, panel menus.

**AC**
- [ ] Playwright visual matrix
- [ ] settings cascade unit tests

Refs: doc 14 §M6; theme-engine.md; settings-framework.md"
issue "M6 — Component completeness" "server,client,ci" \
  "M6.24 Client telemetry + ACTION_LOG + audit sink + dashboards" \
  "Client telemetry + ACTION_LOG audit capture; audit SQL sink; observability dashboards and alert rules in deploy/observability.

**AC**
- [ ] SLO dashboard shows live data from a load-model smoke run

Refs: doc 14 §M6; doc 10; repository-and-audit.md"

echo "== M7 =="
issue "M7 — Example app and SLO validation" "client,server" \
  "M7.25 Market app: metadata, watchlist, blotter, chart, order entry" \
  "Market app metadata definition (watchlist, hierarchical blotter, chart, order entry), simulator scenario configs.

**AC**
- [ ] full Playwright functional suite on the example app

Refs: doc 14 §M7; doc 02 §Example app"
issue "M7 — Example app and SLO validation" "perf,ci" \
  "M7.26 Load generator + staging compose + nightly perf pipeline" \
  "Load generator scenarios (doc 13 load model); staging compose deployment; nightly perf pipeline with SLO assertions.

**AC**
- [ ] all doc-03 SLOs pass on the standard run, including overload degradation phases (D1–D4)

Refs: doc 14 §M7; doc 13"
issue "M7 — Example app and SLO validation" "perf,ci" \
  "M7.27 Rolling-upgrade drill under load" \
  "Scripted drain/upgrade under load.

**AC**
- [ ] O1 demonstrated
- [ ] cross-version protocol matrix green

Refs: doc 14 §M7; doc 11; ADR-0015"

echo "== M8 =="
issue "M8 — Release 1.0" "server,client,ci" \
  "M8.28 Hardening: fuzzing, ZAP, dependency/license audit, soak" \
  "Fuzzing pass, ZAP baseline, dependency/license audit clean, soak run.

Refs: doc 14 §M8; doc 13 §Security"
issue "M8 — Release 1.0" "server,client" \
  "M8.29 Docs: operator, plugin-author, application-author guides" \
  "Operator guide, plugin-author guide, application-author (metadata) guide.

Refs: doc 14 §M8"
issue "M8 — Release 1.0" "ci" \
  "M8.30 Release pipeline: images, charts, artifacts, v1.0.0" \
  "Images, charts, artifacts, tagged v1.0.0.

**AC**
- [ ] MVP acceptance gate (doc 02) signed off

Refs: doc 14 §M8; doc 12 §Versioning"

echo "== Open questions (doc 15) =="
issue "M7 — Example app and SLO validation" "open-question" \
  "OQ1: Is the auxiliary data-only socket needed?" \
  "Default: single socket. Decide after M7 load results. Refs: doc 15 OQ1; doc 08 §Transport."
issue "M4 — Two-tier and virtual tables" "open-question" \
  "OQ3: Snapshot placement for very large tables" \
  "Default: adapter-side cache. Decide by M4 with measurements. Refs: doc 15 OQ3; plugin-host.md §Snapshot service."
issue "M4 — Two-tier and virtual tables" "open-question" \
  "OQ4: CEL performance on the per-record path" \
  "Default: interpreted CEL with caching. Decide by M4 JMH benchmarks. Refs: doc 15 OQ4; doc 06 §Virtual table model."
issue "M3 — Metadata and app shell" "open-question" \
  "OQ5: Multi-window restore UX vs popup blockers" \
  "Default: restore prompt listing windows. Decide by M3 usability pass. Refs: doc 15 OQ5; layout-manager.md."
issue "M1 — Data path vertical slice" "open-question" \
  "OQ6: Decimal handling on the client" \
  "Default: scaled int64 in Protobuf, string in JSON. **Decide by M1 protocol freeze** — shapes types.proto. Refs: doc 15 OQ6; doc 08."
issue "M8 — Release 1.0" "open-question" \
  "OQ7: OIDC providers to certify beyond Keycloak" \
  "Default: Keycloak only. Decide before first external adopter. Refs: doc 15 OQ7; ADR-0011."
issue "M8 — Release 1.0" "open-question" \
  "OQ8: Audit retention/compliance defaults" \
  "Default: 90 days, partition-drop deletion. Decide before production. Refs: doc 15 OQ8; repository-and-audit.md."
glab issue create -t "OQ2: Adapter-group leadership — bus lease adequate?" \
  -d "Default: bus lease. Decide at first production deployment with singleton sources. Refs: doc 15 OQ2; plugin-host.md §adapterGroup." \
  -l "open-question" --yes | tail -1
glab issue create -t "OQ9: Phase 3 view-plugin SDK loading mechanism" \
  -d "Module federation vs import maps. Decide in Phase 3 design. Refs: doc 15 OQ9; doc 02 Phase 3." \
  -l "open-question" --yes | tail -1

echo "== done =="
