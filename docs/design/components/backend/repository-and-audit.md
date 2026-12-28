# Repository SPI and Audit

## Module

`webui-repository-spi` (interfaces; depends only on `webui-common`), `webui-repository-sql`
(standard-SQL implementation + Flyway), `webui-audit` (audit model, `AuditSink` SPI, SQL sink).

## Responsibility

Persistence behind stable SPIs (ADR-0010): workspaces, settings, metadata versions, and
user-owned color themes (ADR-0017) through repository interfaces with a vendor-neutral SQL
implementation; and the audit pipeline — an
`AuditSink` SPI with a SQL sink, asynchronous batching with bounded, observable loss (Q4), and a
synchronous path for security-critical events
([10-observability-and-audit](../../system/10-observability-and-audit.md)).

## Public interface

```java
public interface WorkspaceRepository {
  List<WorkspaceSummary> list(String userId);
  Optional<Workspace> get(String userId, String workspaceId);   // owner-enforced (doc 09)
  void put(String userId, Workspace ws);                        // upsert, optimistic version
  void delete(String userId, String workspaceId);
}

public interface SettingsRepository {
  SettingsBundle load(String userId, String appId);             // all scopes, one round trip
  void put(String userId, SettingScope scope, String key, JsonNode value);  // global|app|view-type
                                               // (panel-scope values ride the workspace viewState,
                                               // not this repository — settings-framework.md)
  void remove(String userId, SettingScope scope, String key);
}

public interface MetadataRepository {
  SemVer save(String appId, SemVer version, String json, String publisher, String contentHash);
  Optional<StoredDefinition> get(String appId, SemVer version);
  Optional<SemVer> activeVersion(String appId);
  boolean activate(String appId, SemVer version, SemVer expectedCurrent); // optimistic flip
  List<VersionInfo> versions(String appId);
}

public interface ThemeRepository {             // user-owned color themes (ADR-0017)
  List<ThemeDoc> list(String userId, String appId);    // owner's themes for this app, full documents
  Optional<ThemeDoc> get(String userId, String appId, String themeId);  // owner-enforced (doc 09)
  Optional<ThemeDoc> put(String userId, String appId, ThemeDoc theme);  // upsert (LWW + revision bump);
                                                       // empty = rejected by a resource guard (cap/size)
  void delete(String userId, String appId, String themeId);
}
// list() returns full ThemeDocs (not summaries): themes are few + small and the client theme store
// needs complete definitions (theme-engine.md ThemeStore.list -> ThemeDefinition[]). The SQL impl uses
// Spring JdbcTemplate (the SqlAuditSink precedent), stays Spring-Boot-free (doc 12), and treats the
// theme document as opaque JSON (server never parses it; owner/provenance are the tenancy key, never
// trusted from the document).

public interface AuditSink {
  void write(List<AuditEvent> batch);          // async path, may throw on sink failure
  void writeSync(AuditEvent event);            // security-critical path, durable on return
}

record AuditEvent(UUID id, long ts, long serverTs, String userId, String sessionId,
                  String sourceIp, String appId, String action, Severity severity, JsonNode detail) {}
```

## Internal design

### SQL implementation (`webui-repository-sql`)

Spring JDBC (`JdbcClient`, plain `jakarta` APIs — no Spring Boot dependency per the doc 12
module rule) over **standard SQL only**: no vendor types, no upsert dialects (`MERGE` avoided;
insert-then-update-on-conflict implemented portably via optimistic retry), JSON stored as
`TEXT`/`CLOB` with application-side parsing. Connection pool: HikariCP; all repository calls run
on virtual threads (request-shaped work, doc 06). Tables keyed by stable subject id (`sub`
claim); every accessor takes `userId` and enforces ownership in the WHERE clause — cross-user
access is structurally impossible, not just checked (doc 09 tenancy).

**Flyway expand/contract discipline** (doc 11 compatibility contract): every schema change ships
as *expand* (add nullable column/table/index; old code runs unmodified) in release N, code
migrates in N, *contract* (drop/rename/constrain) no earlier than N+1. Migrations are
forward-only, numbered, and reviewed against the rule by hand (planned: a check that fails a
migration touching an existing column in its own release). Rolling upgrades therefore never need
schema downgrade.

**H2-and-PostgreSQL dual-run guarantee**: the entire repository test suite (every SPI method,
plus concurrency tests for optimistic paths) runs against H2 (in-memory, the fast path) and
PostgreSQL (Testcontainers) in `mvn verify`; a query that works on only one fails the build. This is the
enforcement mechanism for "standard SQL", not a style guideline.

### Audit pipeline (`webui-audit`)

**SQL sink schema** (doc 10): single append-only table
`audit_event(id, ts, server_ts, user_id, session_id, source_ip, app_id, action, severity, detail_json)`
(`source_ip` since V5, ADR-0053: `''` when there is no one socket, `invalid` when the container's value
is not an IP literal) —
**time-partitioned** via declarative partitioning on PostgreSQL (monthly partitions, created
ahead by the retention job); plain table on H2 (dev scale). No updates, no deletes except
retention; indexes on `(server_ts)`, `(user_id, server_ts)`, `(session_id)`.

**Async batching path**: producers (audit ingest for `ACTION_LOG`, server-originated events)
enqueue into a bounded MPSC buffer (default 64k events); a drainer virtual thread flushes on
arrival: it blocks for the first event, then takes whatever else is already buffered (up to 500
in all) into one JDBC batch insert. It never waits to fill a batch, so an idle sink adds no latency and
batches grow with the load (events arriving during a write are buffered for the next one). Its
200 ms poll timeout only bounds how long a graceful close waits for the drainer to notice. Only
when close has to interrupt a drainer still busy after its 5 s grace is the remainder (at most the
buffer's capacity) written as one batch, not capped at 500. **Overflow policy (Q4)**: when
the buffer is full, events are counted into `audit.dropped{reason=overflow}` and an alert fires —
loss is bounded and observable, never silent, and never backpressures the data path. On **close** the
drainer owns quiescence (it exits only once closed, no writer is mid-offer, and the buffer is empty), so
a write that races the close is still collected rather than stranded; a write arriving *after* close has
nowhere durable to go and is counted as `audit.dropped{reason=shutdown}` — a graceful-stop artefact,
alerted at warning rather than paging like an overflow. A failed batch
write is retried 3 times with backoff while the buffer absorbs; a batch that still fails is counted
as `audit.dropped{reason=sink_error}`. A sink that hangs rather than fails backs the buffer up into
the overflow policy.

**Synchronous path**: security-critical events — login/logout, auth failures (see below), authorization
denials, command submissions (params minus `sensitive` fields, redacted at capture per doc 09),
metadata publishes, rate-limit violations — go through `writeSync` on the caller's virtual
thread: single-row prepared insert, durable before the caller proceeds (the Command Router
budgets this inside L4, command-router.md, and falls back to the async path with an alarm if the
sink degrades past budget — the fallback event itself is audited).

**Auth failures are the exception to "one row per event" (ADR-0044).** A failed HELLO can be caused by
anyone, so a row per attempt would be the attacker's to multiply. A sync row costs a durable insert per
connection, and an async one competes for the buffer every other event shares. So failed HELLOs are
**counted per refusal**, in `swp.handshake.refused` and `auth.failures`, which are never rate-limited.
They are **audited once per window**: one sync `auth.failure.window` row (default 60 s, per instance)
holding counts by phase and reason, and its sources (ADR-0053 D6: a bounded Space-Saving summary, the
top five addresses and how many distinct ones). A refused *token refresh* comes from a session that already has an
identity, so it is still written per event (`auth.refresh.rejected`, sync), at most once per socket.

**Retention jobs**: scheduled (per service instance, lease-guarded so one runs): drop audit
partitions past the retention window (policy-configurable; default 90 days per OQ8 — the
adopting organization's compliance regime decides the final duration/immutability before
production, doc 15), trim
notification history (notification-service.md), and vacuum bookkeeping. H2 fallback uses
`DELETE WHERE server_ts <` batches.

**Phase 2** (doc 10): a Kafka→ClickHouse/OpenSearch sink implements the same `AuditSink`;
the SPI's batch-of-events shape was chosen so that swap is config, not code.

## Interactions

Workspace/Settings Service (CRUD), Metadata Service (versioned definitions), Session Manager /
Command Router / Metadata Service (sync audit events), Audit ingest (client `ACTION_LOG`
enrichment then async write), retention scheduler, `webui-observability` (buffer/drop metrics).

## Failure modes

- Database down: sessions, streaming, and commands continue (doc 11) — workspace/settings writes
  buffer briefly and surface "settings not saved"; async audit buffers then drop-counts;
  sync-audit degradation follows the Command Router fallback.
- Partition missing (job lapse): inserts route to the default partition + alert (PostgreSQL);
  never an insert failure.
- Optimistic conflicts (workspace concurrent save from two windows): typed conflict to the
  client, last-writer never silently wins.

## Performance notes

- Q4 is the governing requirement: bounded, observable loss; `audit.dropped`, buffer depth gauge,
  batch-size/latency timers.
- L4 dependency: sync insert budget < 10 ms p99 — covered by the prepared single-row path and
  measured separately (`audit.sync_write_latency`).
- L7: workspace `get` is one row + one settings round trip; restore interactive < 3 s budget.
- Async inserts are JDBC batches of single-row inserts (one statement, one `executeBatch`) —
  audit volume at C1 (≈ 500 heavy users × ≤ 1 batch/s) is trivial for PostgreSQL; the bound
  exists for pathology, not load.

## Testing notes

- Dual-run suite (H2 + PostgreSQL Testcontainers) over every SPI method — the portability gate.
- Property: audit pipeline under random sink failure/latency injection — total events =
  written + dropped (counted), no silent loss (Q4 invariant test).
- Flyway: migration chain applied from every prior release tag's schema (expand/contract
  verification, doc 11); concurrent optimistic-flip tests for `MetadataRepository.activate`.
- Retention: partition-drop honors the window; never touches the active partition.
