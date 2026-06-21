# Module Designs — Examples, Tools, Deploy

The non-framework trees of the monorepo
([../system/12-monorepo-layout.md](../system/12-monorepo-layout.md)).

### examples/market-app

- **Purpose**: the reference application — proves the framework end-to-end and hosts the
  Playwright + ZAP suites (docs 13, 09). A financial market app: watchlist, order blotter,
  positions, order entry.
- **Key contents**:
  - `metadata/app-definition.json` — the doc-07 examples made real: sources (`src.marketdata`
    on `webui-plugin-kafka` or simulator, `src.oms` on simulator), `table.quotes`,
    `table.positions`, virtual `table.position-summary`, panels (`panel.watchlist`,
    `panel.blotter` with hierarchy, `panel.positions`, order-entry form), `cmd.submit-order`,
    menus, `theme.dark`/`density.compact`, settings, sounds, `defaultWorkspace`. Validated in
    CI against `app-definition.schema.json`; doubles as the golden fixture for
    `webui-metadata` tests.
  - `web/` — thin Vite app: `createApp()` from `@soliscode/app-shell` + custom panel
    registrations; builds the `webui-web` static image.
  - `server/` — simulator source configs (normal/burst/load profiles), demo plugin extensions,
    per-environment `${...}` placeholder values for compose/k8s.
- **Public vs internal**: nothing published; it is a consumer, kept honest by using only
  public package/module APIs.
- **Dependencies**: `@soliscode/app-shell` (web); shaded plugin jars + assemblies (server).
- **Testing**: Playwright functional/multi-window/resilience/visual suites run against it on
  monolith (CI) and two-tier (nightly).

### tools/loadgen

- **Purpose**: headless Java SWP client and load generator — drives the monolith E2E suite and
  the SLO load model (doc 13 §Performance).
- **Key contents**: `com.soliscode.webui.loadgen.client` (plain-Java SWP client over
  `webui-protocol`: connect/resume, subscriptions with viewport scrolling, queries, commands —
  no Spring Boot), `..loadgen.scenario`, `..loadgen.metrics`, CLI main (picocli).
- **Scenario model** (YAML): `{ users: [{profile: heavy|light, count, subscriptions:
  [{view, viewport, scroll: {pattern, intervalMs}}], commandsPerMin}], phases: [{name,
  durationS, sourceRate, inject: burst|gap|disconnect}], target: {url, encoding: proto|json}}`
  — heavy/light profiles match doc 03's load model; phases drive D1–D4 degradation
  assertions.
- **Metrics output**: Micrometer → Prometheus scrape endpoint during the run (joined by the
  staging Prometheus) plus an end-of-run JSON summary (latency histograms, gap/resume counts,
  per-SLO pass/fail) — non-zero exit on SLO violation, making the perf stage a CI gate.
- **Dependencies**: `webui-protocol`, `webui-common`, `webui-observability` (metric names);
  never the server modules — it must remain an independent protocol implementation exerciser.
- **Testing**: scenario-parser unit tests; self-check run against `webui-monolith-app` +
  simulator in CI.

### tools/license-check

- **Purpose**: enforce the OSI/permissive license allowlist across both ecosystems in every
  pipeline (doc 13 §Security testing; doc 12 parent-POM enforcer).
- **Key contents**: `allowlist.yaml` (SPDX ids: Apache-2.0, MIT, BSD-2/3-Clause, ISC,
  EPL-2.0, …; per-dependency exceptions with justification + expiry), a checker script that
  consumes `license-maven-plugin` aggregate output (Java) and `pnpm licenses list --json`
  (npm), normalizes to SPDX, and fails on unknown or denied licenses.
- **Mechanism**: Maven `quality`-stage execution wires the plugin to the allowlist; the pnpm
  side runs in the same CI stage; both write a merged report artifact. Adding a dependency
  with a new license requires an MR touching `allowlist.yaml` (reviewable event).
- **Dependencies**: none on framework code.
- **Testing**: fixture lockfiles/license reports with known violations must fail; allowlist
  schema validated.

### deploy/

- **Purpose**: reference deployments — patterns, not requirements (A3, doc
  [../system/11-deployment-and-operations.md](../system/11-deployment-and-operations.md)).
- **`compose/`**: `monolith.yaml` (webui-monolith + PostgreSQL or H2 + Keycloak dev realm);
  `two-tier.yaml` (N webui-server + M webui-adapter + Kafka + PostgreSQL + Keycloak + nginx LB
  with WS affinity + Prometheus/Grafana/Loki/Tempo) — the staging/perf-run topology; shared
  `.env.example` documenting every `WEBUI_*` variable.
- **`k8s/`**: reference Helm chart `soliscode-webui` — Deployments (server, adapter per
  `adapterGroup`, web), Services + Ingress (WebSocket upgrade, cookie session affinity, long
  idle timeout), HPA on heavy-session/queue-saturation metrics, PodDisruptionBudgets,
  preStop drain hook wired to readiness + `BYE{DRAINING}` (doc 11 §Rolling upgrades),
  liveness/readiness on `/health/live|ready`, ConfigMaps for config trees, Secrets for
  `${...}` placeholder values, optional Kafka/PostgreSQL subcharts for non-prod.
- **`systemd/`**: unit files per role (sandboxing directives, `EnvironmentFile`), LB notes
  (HAProxy/nginx WS config), drain helper script.
- **`observability/`**: the five Grafana dashboards from doc 10 (SLO overview, session
  drill-down, data path, commands, client fleet) as JSON, plus Prometheus alert rules (SLO
  burn rates, queue saturation, plugin health, bus lag, `audit.dropped` overflow). Dashboards
  reference only `webui-observability` canonical metric names; a CI lint cross-checks
  dashboard/alert queries against the metric-name constants.
- **Testing**: compose topologies smoke-booted in nightly CI; `helm lint` + `helm template`
  golden tests; alert-rule syntax check (`promtool`).
