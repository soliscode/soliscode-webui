# ADR-0010 — Pluggable Repositories on Standard SQL; Separate Audit Sink

**Status**: Accepted (amended by ADR-0017)
**Date**: 2026-06-12

> **Amendment (ADR-0017, 2026-06-14):** the Repository SPI family gains a fourth owner-scoped
> repository, `ThemeRepository` (user-owned color themes, keyed by `(userId, appId)`), following
> the same standard-SQL, owner-enforced-tenancy pattern as `WorkspaceRepository`/`SettingsRepository`.

## Context

Durable state is deliberately small: Application Definitions (versioned), Workspaces, settings,
and the audit trail ([06-backend-architecture](../system/06-backend-architecture.md)). Streaming
data never touches the database. Two very different write profiles share the word "persistence":

- **Repositories** (workspaces, settings, metadata): low-rate CRUD, read-on-login, strong
  consistency, owner-scoped access — classic relational work.
- **Audit** (Q4): append-only, high-volume batched writes (every user action, doc 10), where loss
  must be bounded and observable but the sink technology may differ per adopter (SQL today,
  columnar analytics store later).

Adopters run different databases; deployment portability (A3, O5) forbids vendor lock-in. Rolling
upgrades (O1) require schema migrations that old code can run against (ADR-0015). Database
unavailability must not stop streaming ([11-deployment-and-operations](../system/11-deployment-and-operations.md)).

## Decision

- **Repository SPI** (`webui-repository-spi`): `WorkspaceRepository`, `SettingsRepository`,
  `MetadataRepository` interfaces (and `ThemeRepository`, added by ADR-0017 — see the amendment
  above); consumers depend only on the SPI.
- **AuditSink is a separate SPI** (`AuditSink.write(List<AuditEvent>)` in `webui-audit`), not a
  fourth repository: writes are batched and async behind a bounded buffer with an overflow
  counter — loss is observable, never silent (Q4). A **Phase 2 columnar audit sink option**
  (Kafka → columnar store) is anticipated by this separation.
- Default implementation `webui-repository-sql`: Spring JDBC over **standard SQL only** — no
  vendor extensions — **verified by running the full repository test suite against both H2 and
  PostgreSQL in CI**. H2 serves dev/test; PostgreSQL is the production default.
- Schema is managed by **Flyway**, with migrations written expand/contract so version N runs
  against N+1's contract phase (the database leg of ADR-0015's N±1 rule, enabling O1).

## Alternatives considered

- **JPA/Hibernate.** Rejected: the entity model here is small and document-shaped (JSON
  workspaces, versioned metadata blobs); an ORM adds a large dependency, dialect-specific SQL
  generation that undermines the dual-database verification strategy, and session/caching
  semantics with nothing to cache. Plain JDBC keeps the SQL visible and provably standard.
- **Vendor-optimized SQL (PostgreSQL JSONB operators, listen/notify).** Rejected: tempting for
  metadata/workspace JSON, but breaks the portability contract (A3); anything vendor-specific
  would belong in an *additional* SPI implementation, never the default.
- **NoSQL/document store as default.** Rejected: adds an operational dependency most adopters
  don't already run, for data volumes a single relational schema handles trivially; relational
  transactions also make versioned-metadata activation atomic.
- **Audit through the Repository SPI.** Rejected: audit's append-only batched profile, retention
  policies (OQ8), and likely Phase 2 sink divergence make it a different contract; forcing it
  through CRUD repositories would couple its throughput needs to the CRUD implementation.

## Consequences

**Positive**: adopters can implement the SPI for their store of record; CI proves SQL portability
on every build rather than asserting it; Flyway expand/contract makes rolling upgrades safe;
streaming is fully decoupled from database availability (writes buffer, UX surfaces "settings not
saved", audit overflow alarms).

**Negative**: standard-SQL-only forgoes useful vendor features; two-database CI adds build time;
the bounded audit buffer means audit events *can* be dropped under sustained database outage —
accepted, because the alternative (blocking or unbounded memory) violates D3, and the loss is
counted and alarmed (Q4).

**Follow-up obligations**: repository test suite runs on H2 + PostgreSQL via Testcontainers in
CI; settle audit retention/immutability defaults before production (OQ8); design the Phase 2
columnar sink against the existing `AuditSink` contract; migration review checklist enforcing
expand/contract discipline.
