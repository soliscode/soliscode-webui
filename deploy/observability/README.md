# deploy/observability

Grafana reference dashboards and Prometheus alert rules for the SolisCode WebUI servers
(docs/design/system/10-observability-and-audit.md §Reference dashboards; doc 03 SLOs; doc 12
§monorepo layout). Vendor-neutral reference stack — Grafana+Prometheus is the reference, not a
requirement (A3).

```
deploy/observability/
├── dashboards/      5 importable Grafana dashboards (plain dashboard JSON)
├── alerts/          Prometheus alerting rules (swp.rules.yml)
└── prometheus/      example scrape config (prometheus.example.yml)
```

## Scrape surface

The monolith (and adapter) expose Micrometer metrics at `/actuator/prometheus` and
liveness/readiness at `/actuator/health/{liveness,readiness}`. The management surface is limited to
`health,prometheus,info` on the internal network (doc 09) — scrape from inside the cluster. See
`prometheus/prometheus.example.yml`.

**Metric naming.** Queries use the Micrometer→Prometheus rendering of the doc-10 catalog: dots
become underscores, counters gain `_total`, and timers are base-seconds
(`_seconds_count` / `_seconds_sum` / `_seconds_max`, plus `_seconds_bucket` **only** when the timer
publishes a percentile histogram).

## Dashboards

Import via the Grafana UI (**Dashboards → New → Import → Upload JSON**) or file-based provisioning;
each prompts for a `DS_PROMETHEUS` data source on import.

| File | Dashboard | Covers |
|------|-----------|--------|
| `slo-overview.json` | SLO Overview | every doc-03 SLO at a glance + capacity + audit (Q4) |
| `session-drilldown.json` | Session Drill-down | sessions/subscriptions, frame lanes, queue depth, resume outcomes |
| `data-path.json` | Data Path | source rates, bus lag, view-engine apply, conflation, heap |
| `commands.json` | Commands | command throughput, routing/ack latency, audit fallback |
| `client-fleet.json` | Client Fleet | long frames, reconnects, resume, panel count, dropped metrics |

## Live vs pending metrics

This is a **reference** set sized to the full doc-10 catalog, so panels/alerts that depend on
not-yet-instrumented metrics simply read *No data* / never fire until that instrumentation lands
(Prometheus evaluates an absent series to an empty vector). The M7 SLO pipeline (#26) exercises the
full set under the standard load model.

**Live today (M6.24):** `swp_sessions_active`, `swp_subscriptions_active`, `swp_subscriptions_rows`
(gauges); `swp_frames_out_total{lane}` (counter); the audit pipeline
(`audit_dropped_total{reason}` — incl. `reason=shutdown`, alerted at warning rather than paging,
`audit_buffer_depth`, `audit_command_fallback_total{disposition}`,
`audit_session_fallback_total{disposition}`,
`audit_sync_write_latency_seconds_*`, `audit_batch_write_latency_seconds_*`); the aggregated client
fleet (`client_long_frames_total`, `client_ws_reconnects_total`, `client_resume_duration_seconds_*`,
`client_panel_count_*`, `client_metrics_dropped_total{reason}`, all tagged `origin=client`); plus
the actuator/JVM metrics (`up`, `jvm_memory_used_bytes`, `process_cpu_usage`).

**Pending later milestones:** `swp_sessions_heavy`, `swp_session_row_updates_total`,
`swp_writer_queue_depth`, `swp_conflation_*`, `swp_command_routing_overhead_*` /
`swp_command_ack_latency_*`, `swp_resume_outcome_total`, `view_engine_*`, `bus_*` / adapter +
`plugin_health`, and the client `freshness` / `input_latency` / `apply_latency` / `memory_estimate`
/ `link.*` timers. **Latency-percentile** panels/alerts additionally require those timers to publish
histogram buckets (`*_seconds_bucket`), enabled with the SLO timers in M7.

> **Name to reconcile:** the dashboards/alerts assume `bus_consume_lag_seconds` (a seconds-unit
> gauge). Doc 10 lists the catalog name as `bus.consume.lag{topic}` without a declared unit — when the
> bus instrumentation lands (M7), register it in seconds (or with `.baseUnit("seconds")`) so the
> rendered name matches, otherwise update the two `bus_consume_lag_seconds` exprs to the actual name.

## Alerts

`alerts/swp.rules.yml` — 7 groups, severity `warning`/`critical`, thresholds keyed to the doc-03 SLO
IDs: availability (`up`), capacity (C1/C3), **audit (Q4 — dropped events page critical)**, client
fleet (L3/L9), latency SLOs (L1/L4/L5, pending histograms), data-path backpressure (D3/L6, pending),
and plugin health (pending). Validate with `promtool check rules deploy/observability/alerts/swp.rules.yml`.
