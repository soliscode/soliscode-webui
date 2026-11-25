# 10 — Observability and Audit

## Stack

- **Logging**: SLF4J → Logback, JSON lines (logstash-encoder), correlation fields on every line:
  `sessionId`, `userId`, `subId`/`correlationId` where applicable, `traceId`. Client logs/errors
  ship to the server (`CLIENT_METRICS`/error reports) and are emitted into the same pipeline
  tagged `origin=client`.
- **Metrics**: Micrometer everywhere; Prometheus scrape endpoint per service; **Grafana**
  reference dashboards shipped in `deploy/observability/` (one per dashboard listed below).
- **Tracing**: OpenTelemetry (Micrometer Tracing → OTLP). Trace contexts propagate across the
  bus (Kafka headers) so a command trace spans client→gateway→router→adapter→plugin and back.
  Data-path tracing is sampled (head-based, low rate) — never per-record.
- All three pipelines are vendor-neutral (OTLP/Prometheus formats); Grafana+Prometheus+Loki+Tempo
  is the reference setup, not a requirement (A3).

## Metric catalog (canonical names)

SLO IDs reference doc 03. All timers publish p50/p95/p99 histograms.

### UI server

| Metric | Type | SLO |
|--------|------|-----|
| `swp.sessions.active` / `swp.sessions.heavy` | gauge | C1 |
| `swp.subscriptions.active`, `swp.subscriptions.rows` | gauge | C3 |
| `swp.session.row_updates` (per-session rate, summarized) | counter | C5 |
| `swp.frames.out{lane=command\|control\|snapshot\|data}` | counter | D1 |
| `swp.handshake.refused{reason}`: every refusal before the handshake, never rate-limited (ADR-0044); `origin_not_allowed` is the `Origin` check on a request to `/swp`, upgrade or not, refused with `403` before a socket exists (doc 09) | counter | — |
| `auth.failures{phase=hello\|refresh, reason}`: token failures by fixed reason; `validator_error` = the IdP unreachable when asked (ADR-0044) | counter | — |
| `swp.writer.queue_depth{lane}` | gauge | D3 |
| `swp.conflation.cadence_achieved` | histogram | L6 |
| `swp.conflation.coalesce_ratio` | gauge | — |
| `swp.command.routing_overhead` (receive→forward) | timer | L4 |
| `swp.command.ack_latency` (receive→ack sent) | timer | L5 |
| `swp.resume.outcome{result=continuous\|gap}` | counter | L9 |
| `view.engine.apply_latency` (bus receive→view delta) | timer | L1 budget |
| `view.engine.tables`, `view.engine.memory_bytes` | gauge | R3 |
| `bus.consume.lag{topic}` | gauge | L1/L2 |

### Adapter server

| Metric | Type | SLO |
|--------|------|-----|
| `bus.records.in{source}` / `bus.records.out{table}` | counter | C4 |
| `adapter.ingest_latency{source}` (source→bus publish) | timer | L1 budget |
| `adapter.throttle.dropped{source}` / `.coalesced{source}` | counter | — |
| `plugin.health{plugin,source}` | gauge | — |
| `plugin.command.exec_latency{source}` | timer | (excl. from L4/L5) |

### Client (shipped via `CLIENT_METRICS`, aggregated server-side)

| Metric | SLO |
|--------|-----|
| `client.freshness` (srcTimestamp→render commit, sampled probe rows) | L1/L2 |
| `client.input_latency` (event→next paint, PerformanceEventTiming) | L3 |
| `client.long_frames` (Long Animation Frames count) | L3 |
| `client.apply_latency` (worker receive→store applied) | — |
| `client.memory_estimate`, `client.panel_count`, `client.row_count` | R1/C2/C3 |
| `client.ws.reconnects`, `client.resume_duration` | L9 |
| `client.workspace.restore_interactive_ms` / `.hydrated_ms` | L7/L8 |
| `client.link.broadcasts`, `client.link.sources` (panel linking, ADR-0031) | — |

> **`client.link.broadcasts` counts BROADCASTS only.** Framework panel events (ADR-0032) are
> deliberately excluded: they are a much larger population — every user row action in every table
> panel, declared linking or not — and folding them in would make the note below wrong rather than
> merely incomplete. They carry no counter of their own today.
>
> **Both link metrics changed meaning at ADR-0031, in the same release.** `client.link.sources`
> replaces `client.link.members{channel}`: it counts how many panels a panel FOLLOWS (fan-in), with no
> dimension — a channel is now named after a panel instance, so the allow-listed `{channel}` tag had
> nothing bounded left to allow-list. And `client.link.broadcasts` counts user selections in every
> emitting panel rather than broadcasts by *linked* panels, because a panel now owns its channel
> whether or not anyone follows it. Expect a level shift in both series at that deploy; neither is a
> regression. The old name left `CLIENT_CATALOG` in the same change, so it is dropped-and-counted
> rather than accepted from a forger.

### Reference dashboards

1. **SLO overview** — every doc-03 SLO with thresholds and burn-rate alerts.
2. **Session drill-down** — per-session lanes, queue depths, cadence, row rates.
3. **Data path** — source rates, bus lag, view-engine latency, conflation ratios.
4. **Commands** — rates, routing overhead, ack latency, rejects/timeouts by command.
5. **Client fleet** — freshness/input-latency distributions, long frames, memory.

Alert rules (Prometheus format) ship next to dashboards: SLO burn rates, queue saturation,
plugin health, bus lag, audit-buffer overflow.

## User-action audit

Purpose: support ("what did the user do/see") and auditing (regulated-environment trail).

- **Client capture**: the app shell instruments semantic actions — panel open/close/move, view
  open, subscribe parameters changed (sort/filter), command submitted, settings changed,
  workspace saved/loaded, notification interactions, **entering link pick mode**
  (`panel.pick-start`, `detail: {pickId}` — recorded when the header's `Link to` button is pressed,
  so a `panel.pick-start` with no following `panel.link` is the ordinary shape of a pick the user
  cancelled, not a fault), **panel link/unlink**
  (`detail: {source}` on `panel.link`; `detail: {source, by, window?}` on `panel.unlink` — ONE
  event per edge, naming the source panel's instance id, and on an unlink also the window that
  issued the cut, since a cut can arrive from another window; ADR-0016 as amended by ADR-0031, which
  replaced the pre-#170 `{channel}`), **theme create/copy/save/delete/select** (`detail: {themeId}`,
  ADR-0017). Context-driven re-subscribes are *not* user actions (they are link reactions, not user
  intent) — only the explicit link/unlink is audited. Events are `{ts, windowId, panelId, action,
  detail}` — batched into `ACTION_LOG` frames (lowest-priority lane, ≤ 1 batch/s, local ring buffer
  with bounded loss-on-crash).
- **Server enrichment**: session id, user id, roles, the socket's source address (`source_ip`,
  ADR-0053), server receive time, app/version.
  Server-originated audit events (auth, authorization denials, command routing with outcome,
  metadata publishes, rate-limit hits) join the same stream.
- **Session lifecycle is server-originated, not client-reported.** `session.start` is written on the
  authenticated handshake, `session.resume` after a successful RESUME's replay
  (`detail: {previousSourceIp}`, its `source_ip` the new socket's; ADR-0053, as amended for #352) and
  `session.end` on BYE (`detail: {reason}`), all on the **sync/durable** path. They are deliberately
  NOT client actions: a client-reported login is recorded *before* a session exists (so there is no
  subject to attribute it to) and rides the lowest-priority telemetry lane, which the login redirect —
  or the tab close that follows a logout — tears down before it can flush.
- **Auth failures (ADR-0044).** `auth.failure.window` is written once per window in which any auth failure (HELLO or
  refresh) was counted:
  severity WARNING, with no identity (there is none before authentication) and
  `detail: {windowStartMicros, windowEndMicros, byPhase:{hello|refresh:{reason:count}},
  sources:{distinct, top:[{address, count, error?}], saturated?}}` (ADR-0053 D6: a Space-Saving summary of
  1024 counters per window, so a heavy hitter is never crowded out; the top five recorded).
  `auth.refresh.rejected` is written per refused token refresh, with the session's identity and
  `detail: {reason}`. Both go on the sync path; `audit.session.fallback` counts a degrade of either.
- **`ACTION_LOG` action ids are allow-listed** (the audit twin of the `CLIENT_METRICS` catalog): a client
  event whose `action` is not a known framework action — a synthetic id, or a **forged** server-originated
  one (`session.start`/`session.resume`/`command.submit`/…) — is recorded under `action.unknown`, its claimed id preserved
  in the detail. So a forged row can never masquerade as a genuine framework action in audit queries or
  alerting, while staying visible for forensics. The allow-list must track the client's `recordAction`
  call sites.
- **Storage**: `AuditSink` SPI (doc 06). MVP: SQL sink — single append-only table
  `audit_event(id, ts, server_ts, user_id, session_id, app_id, action, severity, detail_json)`,
  time-partitioned (declarative partitioning on PostgreSQL; plain table on H2), with retention
  jobs. Phase 2: Kafka→ClickHouse/OpenSearch sink for high-volume querying; the SPI keeps both
  options open (per the persistence decision).
- **Delivery guarantees**: async batched writes with bounded buffer; overflow increments
  `audit.dropped` and raises an alert (Q4 — loss is bounded and observable). Security-critical
  events (login, command submit) are written synchronously on the session's virtual thread.
- **Access**: audit data is server-side only; an admin query API/UI is Phase 2. Sensitive command
  params marked `sensitive` in metadata are redacted at capture (doc 09).

## Health and readiness

Each service exposes liveness (process up) and readiness (bus connected, repository reachable,
plugins started, **not draining**) via Spring Boot Actuator health probes —
`/actuator/health/liveness` and `/actuator/health/readiness` — with a `readiness` health group that
includes the service's own contributor (the adapter's `adapterReadiness`, the monolith's
`monolithReadiness`) plus the framework readiness state. Readiness gates LB membership and
rolling-upgrade orchestration (doc 11); a drain (graceful shutdown) flips the monolith's readiness
DOWN ahead of the actual stop via a shared `DrainState` flag so new sessions route elsewhere while
existing ones finish. Scrape metrics at `/actuator/prometheus`; the management surface is limited to
`health,prometheus,info` on the internal network (doc 09).
