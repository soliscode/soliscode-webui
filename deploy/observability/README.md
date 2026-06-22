# deploy/observability

Grafana reference dashboards and Prometheus alert rules (docs/design/system/
10-observability-and-audit.md §Reference dashboards; doc 12 §monorepo layout).

Status (M6.24):

- **Server scrape surface — live.** The monolith (and adapter) expose Micrometer metrics at
  `/actuator/prometheus` and readiness/liveness at `/actuator/health/{readiness,liveness}`. The
  UI-server catalog so far: `swp.sessions.active`, `swp.subscriptions.active`,
  `swp.subscriptions.rows` (gauges), and `swp.frames.out{lane}` (counter). More of the doc-10
  catalog (conflation cadence, command ack latency, view-engine apply latency, bus lag, client
  telemetry, audit-buffer) lands with the later M6.24 slices.
- **Dashboards + alert rules — pending (M6.24 slice 5).** The 5 reference dashboards (SLO overview,
  session drill-down, data path, commands, client fleet) and the Prometheus alert rules ship here
  then, and are exercised by the M7 SLO pipeline (#26).
