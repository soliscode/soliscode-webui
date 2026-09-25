# ADR-0009 — Unified Capability-Based Data-Source Plugin SPI

**Status**: Accepted (amended by [ADR-0036](adr-0036-plugin-threading-and-embedded-libraries.md) and
[ADR-0037](adr-0037-tck-ships-as-its-own-artifact.md) — ADR-0036's own strike of the "plugins never
create raw threads" bullet below is still outstanding with #207, so that bullet reads as live and is not)
**Date**: 2026-06-12

## Context

Custom server-side code enters the framework through data-source plugins hosted on the Adapter
Server. Plugins must cover three interaction shapes: streaming subscriptions (push keyed
Records), on-demand queries, and command execution with an ack/result lifecycle (L4/L5). Real
sources usually span shapes — a JDBC source does query + polling-subscribe + command via DML; the
market simulator does subscribe + command; downstream order systems (out of scope per A7) are
reached through the same plugins. Each shape shares the expensive parts: lifecycle, configuration
against a declared schema, health reporting that drives client staleness (`TABLE_STATUS`),
metrics, and failure isolation. Plugins are deployment-time artifacts installed by operators —
trusted code, isolated for fault containment, not sandboxed
([09-security](../system/09-security.md)).

## Decision

**One unified, capability-based SPI** — `DataSourcePlugin` in `webui-datasource-spi` — instead of
separate subscribe/query/command SPIs ([06-backend-architecture](../system/06-backend-architecture.md)):

- A plugin's `PluginDescriptor` declares which of the capabilities `SUBSCRIBE`, `QUERY`,
  `COMMAND` it supports; the Plugin Host routes only declared capabilities to it. Lifecycle
  (`init/start/stop/health`), config, and context are defined once.
- **Discovery and isolation**: plugins are discovered via `ServiceLoader` from plugin jars in a
  configured directory, each loaded in an **isolated child-first classloader**; instances are
  created per *source definition* in metadata (one plugin class, many configured sources).
  Listener exceptions and plugin crashes are contained by the host; health transitions flow to
  clients as staleness.
- `PluginContext` provides namespaced Micrometer metrics, an SLF4J logger, schema-validated
  config, and a virtual-thread scheduler — plugins never create raw threads.
- ~~A **plugin TCK** ships inside `webui-datasource-spi`~~ **— amended by
  [ADR-0037](adr-0037-tck-ships-as-its-own-artifact.md): the TCK ships as its own artifact,
  `webui-datasource-tck`, and this module publishes no test-jar.** The kit itself is unchanged: a
  reusable test kit every plugin module runs, asserting the SPI contract (capability behavior, lifecycle
  ordering, listener threading, failure containment) so third-party plugins can self-certify. Only where
  it ships moved, because a test-jar cannot carry the JUnit its consumers need without leaking it to
  everyone who depends on the SPI.

## Alternatives considered

- **Separate SPIs per concern (DataPlugin, QueryPlugin, CommandPlugin).** Rejected: most real
  sources implement two or three concerns against one connection/config/credential set; separate
  SPIs force either duplicated lifecycle/config/health plumbing per interface or an awkward
  shared-base hierarchy. A command SPI split off from data also splits routing, metadata
  declaration, and TCK coverage for no modeling gain — capabilities express the same variability
  in one contract.
- **OSGi or a module-system-based plugin framework.** Rejected: heavyweight for the need;
  `ServiceLoader` + child-first classloaders deliver the required discovery and fault-containment
  isolation without imposing bundle metadata and a resolver on plugin authors (A10 favors the
  simplest sufficient mechanism).
- **Spring-managed plugin beans.** Rejected: would couple plugin authors to Spring and violate
  the module rule that libraries stay framework-light (ADR-0012); plugins should be plain Java
  against a small SPI jar.

## Consequences

**Positive**: one SPI to learn, document, version, and TCK; capability flags let the Plugin Host,
Command Router, and metadata validation reason uniformly about what a source can do; MVP plugins
(JDBC/SQL, REST, Kafka consumer, market simulator) all fit without special cases.

**Negative**: the interface carries methods a minimal plugin doesn't implement (unsupported
capabilities throw/are never called — mildly inelegant); classloader isolation brings the usual
costs (duplicate dependency copies per plugin, careful SPI-boundary type sharing); isolation is
explicitly **not** a security sandbox — a documented trust boundary operators must understand.

**Follow-up obligations**: full interface design at `components/backend/plugin-spi.md`; TCK runs
in every plugin module's CI build; SPI version declared in the plugin jar manifest with
compatibility rules tied to ADR-0015; document the trust boundary in operator-facing docs.
