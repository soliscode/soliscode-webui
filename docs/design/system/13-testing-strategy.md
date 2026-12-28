# 13 — Testing Strategy

The strategy compensates for a solo-developer team (A10): every layer has an executable
contract, and the SLOs are regression-tested by machines, not by review.

## Unit tests

- **Server**: JUnit 5 + Mockito. Hot-path components (view engine operators, conflation
  scheduler, sequencing/resume logic, protocol codec) get exhaustive state-machine tests plus
  **property-based tests** (jqwik): e.g. "any interleaving of upserts/patches/deletes through
  filter+sort+viewport yields the same final view as batch recomputation", "conflation never
  drops the latest value per key", "resume replay equals uninterrupted stream". Coverage gates
  per Q2.
- **Client**: Vitest + Testing Library. PanelStore delta application, codec round-trips,
  cascade resolution (settings), leader-election state machine (mocked locks/channels), command
  tracker lifecycle.

## Contract and integration tests

- **Protocol contract**: a shared test-vector suite (JSON files of frame sequences + expected
  states) executed by both the Java and TypeScript codecs/state machines — drift between client
  and server implementations fails both builds. Cross-version matrix: current client vs previous-minor
  server and vice versa (Q3, O1).
- **Transport SPI contract**: one behavioral suite run against in-proc and Kafka
  (Testcontainers) — ordering per key, snapshot-then-delta consistency, demand union,
  notification fan-out (`webui-transport-tck`).
- **Plugin TCK**: every plugin runs the SPI conformance kit (lifecycle, health transitions,
  listener error containment, capability semantics) plus its own source-specific tests
  (Testcontainers: PostgreSQL for SQL plugin, WireMock for REST, Kafka for consumer plugin).
- **Repository**: full suite against H2 and PostgreSQL (standard-SQL guarantee).
- **Monolith E2E**: headless SWP client (from `tools/loadgen`) against `webui-monolith-app` with
  the simulator — subscribe/snapshot/delta correctness, viewport scrolling, sort/filter changes,
  command lifecycle, resume after induced disconnect, gap after buffer overflow, metadata push.
- **Security integration**: Keycloak Testcontainer — login, refresh, expiry, role enforcement on
  subscribe/command, rate-limit behavior, origin checks.

## Browser tests (Playwright)

Run against the example app on the monolith (locally, and before each release: ADR-0056 D5) and
two-tier (planned, nightly):

- Functional: login, menus, open views, grid interactions (sort/filter/search/edit/expand,
  column drag/resize/groups), charts render and stream, forms validate and submit, notifications
  + sounds (audio stubbed), theme switching (both axes), settings cascade, workspace save/restore.
- Multi-window: SharedWorker connection sharing across `window.open` windows (Chromium +
  Firefox + WebKit), leader-election fallback (SharedWorker disabled via flag), window close/
  reopen, panel move across windows.
- Resilience UX: kill server → stale indicators < 500 ms; restart → resume; force gap →
  re-snapshot without phantom rows.
- Visual regression on themed components (Playwright screenshots, per theme axis combination).

## Performance tests (SLO enforcement)

- **Load model** (the standard run, from doc 03): 500 heavy + 2,000 light simulated users via
  `tools/loadgen` (headless Java SWP clients, Protobuf), simulator sources at 100k/sec normal
  ramping to 500k/sec peak bursts, command mix at per-user realistic rates. Runs against the
  staging two-tier deployment.
- **Assertions**: every SLO in doc 03 evaluated from Prometheus after the run; the run is
  planned as a nightly and release check that fails on violation (not built; plan task 26). Degradation policy (D1–D4) verified by
  overload phases in the scenario (e.g. assert ack latency holds while cadence drops).
- **Client-side performance**: instrumented Playwright sessions (a few real browsers join the
  load run) measure L1/L3/L6/L7/L8/R1/R2 from inside the browser; CDP metrics for memory/CPU.
- **Microbenchmarks**: JMH for view-engine operators, conflation map, codec (regression-tracked,
  informational not gating).
- **Soak**: 24 h weekly run at normal load — memory growth, fd leaks, audit-buffer health.

## Security testing

- Static: the licence gate in every `mvn verify` (Q1); before each release, `pnpm audit:client` and the
  OWASP dependency-check audit of the server (ADR-0056 D5); secret scanning (gitleaks,
  not built: #397).
- Dynamic: OWASP ZAP baseline scan against the example app (CSP/headers/cookies), authenticated
  scan Phase 2.
- Protocol fuzzing: malformed/oversized/out-of-order frames against the gateway (no crash, typed
  errors, no resource leak — asserted via metrics).
- AuthZ matrix test: generated from metadata — every (role, resource, operation) combination
  exercised against expected allow/deny.

## Test data and environments

- The **simulator plugin** is the universal data source for tests: deterministic seeds,
  configurable rates/cardinalities, scripted scenarios (burst, gap, source-down) — the same
  scenarios drive integration, browser, and load tests.
- Tiers, all run locally (ADR-0056 D5; doc 12, "Where the checks run"). Built: before a merge, the gates the
  change needs; before a release, all of `tools/release/gates.list` (unit, contract, Testcontainers and static
  checks, the Playwright Chromium suites on the monolith, and the template gates) and the two audits. Planned: nightly (full browser
  matrix, two-tier integration, load model, fuzzing), and soak and the cross-version matrix at a
  release.
