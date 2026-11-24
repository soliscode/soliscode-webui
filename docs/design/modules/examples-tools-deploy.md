# Module Designs — Examples, Tools, Deploy

The non-framework trees of the monorepo
([../system/12-monorepo-layout.md](../system/12-monorepo-layout.md)).

### examples/market

- **Purpose**: the reference application from **metadata alone** (doc 16 G5, #300/#301): a trading
  desk built from one document and the finance pack, served by the stock shell entry
  (`client/apps/demo`, which has no app-specific code since ADR-0049). It is the release's proof that an
  application needs no client code.
- **Key contents** (no code: metadata, configuration and docs only):
  - `metadata/market.json` (metadataVersion 1.25): one market-simulator source serving every table, with
    `pricesFromBook` (#302), so one symbol is one market everywhere: the watchlist price, the candle
    close, the last trade and a market order's fills come from one order-book model (`prices`,
    `blotter`, `ohlc-bars`, `book`, `trades`); the
    watchlist, the blotter with hierarchy and the order-entry form (core types); the finance pack's
    candlestick, order book, depth chart, depth ladder (with click-to-trade mapped to `cmd.limitOrder`,
    ADR-0048) and time and sales; a `defaultWorkspace` opening all eight with the six followers linked
    to the watchlist, the five finance followers declaring `onUnlink: "keep"` (ADR-0050), so an
    unlinked one keeps its instrument; `chrome.eventLog`. The simulator scenario is the source's `config`.
  - `README.md`: what it shows, `pnpm market`, and the two-halves operator route.
- **How it runs**: never a classpath-bundled profile document (a bundled document may not name a pack
  type, ADR-0046 D5). `tools/run-market.sh` (`pnpm market`) builds the jar, the pack and the packages
  the stock shell imports (`demo^...`, #387), installs the pack's `dist/` into a scratch
  `webui.packs.dir`, and starts the monolith with
  `--webui.metadata.bundled=file:examples/market/metadata/market.json` and the stock shell.
- **Testing**: `ExampleDocumentsTest` validates the document against the core types plus the checked-in
  pack declarations. `pnpm --filter demo e2e:market` (gate `e2e-market`) runs the functional suite
  against the same setup through `tools/e2e-monolith.sh`: the first run and its links, a watchlist
  selection re-pointing every finance panel, order entry into the blotter, and a ladder click trading;
  it fails if the pack does not load.
- **Superseded plan**: an earlier version of this section described an `examples/market-app` with a
  thin `web/` Vite app, custom panel registrations, Kafka sources and `server/` simulator profiles. G5
  replaced that: the app is metadata only, and the shell is the stock one.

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
