/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.ingest.ThrottleConfig;

/**
 * Adapter configuration surface (server-apps-and-plugins.md §webui-adapter-app), bound from the
 * {@code webui.} prefix. Secrets are never carried here: per-source secrets resolve from the
 * environment via metadata {@code ${...}} placeholders (doc 07); this slice carries the hand-built
 * source list until the Metadata Service produces {@link SourceDefinition}s (see SourceDefinition).
 *
 * @param transport bus implementation; only {@code kafka} is supported by the adapter (the monolith
 *                  uses {@code inproc}). Defaults to {@code kafka}.
 * @param kafka     Kafka bootstrap + topic namespace
 * @param plugins   plugin discovery directory (empty ⇒ no plugins are loaded, unless
 *                  {@code webui.adapter.dev-simulator} opts in to the compiled-in simulator)
 * @param adapter   adapter-group identity, autostart switch, and the sources to run
 */
@ConfigurationProperties(prefix = "webui")
public record AdapterProperties(
        @DefaultValue("kafka") String transport,
        @DefaultValue Kafka kafka,
        @DefaultValue Plugins plugins,
        @DefaultValue Adapter adapter) {

    /**
     * The Kafka transport's connection settings.
     *
     * @param bootstrap {@code host:port} Kafka bootstrap string
     * @param namespace topic-name prefix isolating this deployment's topics on a shared broker
     *                  (empty for a dedicated broker)
     */
    public record Kafka(
            @DefaultValue("localhost:9092") String bootstrap,
            @DefaultValue("") String namespace) {
    }

    /**
     * Where the adapter loads plugins from.
     *
     * @param dir directory of shaded plugin jars (blank ⇒ none: no plugins are loaded and configured
     *            sources fail to start, unless {@code devSimulator} opts in to the compiled-in simulator)
     */
    public record Plugins(@DefaultValue("") String dir) {

        boolean configured() {
            return dir != null && !dir.isBlank();
        }
    }

    /**
     * This adapter's group membership, startup behaviour and sources.
     *
     * @param group        adapter-group id for static source assignment (doc 04); leadership lands later
     * @param autostart    start the configured sources on application-ready (false leaves the host idle,
     *                     e.g. for a context smoke test without a broker)
     * @param devSimulator EXPLICIT dev/test opt-in to the compiled-in market simulator. Off by default
     *                     so a production adapter with an unset {@code webui.plugins.dir} fails closed
     *                     (its configured sources won't resolve) rather than silently serving demo data.
     * @param sources      the sources this adapter runs
     */
    public record Adapter(
            @DefaultValue("default") String group,
            @DefaultValue("true") boolean autostart,
            @DefaultValue("false") boolean devSimulator,
            @DefaultValue List<Source> sources) {
    }

    /**
     * A configured source. {@code config} values are strings (the plugin parses them); {@code tables}
     * lists the tables this source serves with their key columns.
     *
     * @param id              the source instance's id, unique within the adapter (becomes
     *                        {@link SourceDefinition#sourceId()})
     * @param pluginId        the plugin to run, resolved against the loaded plugin registry
     * @param config          the plugin's config, as strings the plugin parses
     * @param tables          the tables this source serves
     * @param inboundThrottle the source's inbound-throttle policy (unset fields ⇒ no throttle)
     * @param singleton whether this is a singleton-by-nature source — the host runs at most one active
     *                  instance across the adapter group, electing it via the transport lease
     *                  (plugin-host.md §adapterGroup). Default {@code false} (naturally-partitioned: runs
     *                  on every member). A singleton source needs a lease-capable transport (Kafka).
     */
    public record Source(
            String id,
            String pluginId,
            @DefaultValue Map<String, String> config,
            @DefaultValue List<Table> tables,
            @DefaultValue InboundThrottle inboundThrottle,
            @DefaultValue("false") boolean singleton) {

        SourceDefinition toDefinition() {
            return new SourceDefinition(id, pluginId, config,
                    tables.stream().map(Table::toSpec).toList(), inboundThrottle.toConfig(), singleton);
        }
    }

    /**
     * Per-source inbound-throttle config (metadata {@code inboundThrottle}, doc 07). Unset fields ⇒ no
     * throttle. {@code drainInterval} keeps the host default.
     *
     * @param maxUpdatesPerSecPerKey per-key rate limit; {@code 0} = unlimited
     * @param maxUpdatesPerSec       absolute per-source rate limit; {@code 0} = unlimited
     * @param coalesce               merge over-rate updates (true) vs. drop-count them (false)
     */
    public record InboundThrottle(
            @DefaultValue("0") int maxUpdatesPerSecPerKey,
            @DefaultValue("0") int maxUpdatesPerSec,
            @DefaultValue("true") boolean coalesce) {

        ThrottleConfig toConfig() {
            return new ThrottleConfig(maxUpdatesPerSecPerKey, maxUpdatesPerSec, coalesce,
                    ThrottleConfig.DEFAULT_DRAIN_INTERVAL);
        }
    }

    /**
     * A table a configured source serves.
     *
     * @param id         table id
     * @param keyColumns the table's key columns (at least one)
     * @param sourceOptions per-table options the plugin reads — {@code topic} for the Kafka consumer,
     *                      {@code query} for SQL. Both plugins REFUSE a table without theirs, so before
     *                      #217 no adapter table could serve either. Relaxed binding makes the operator
     *                      key {@code source-options}, like its {@code key-columns} sibling.
     *                      <p>Unlike the monolith's metadata path, {@code ${...}} here is <b>Spring's</b>
     *                      property placeholder with Spring's semantics — this module has no
     *                      {@code webui-metadata} dependency and so no {@code resolveEnv}, and the
     *                      unresolved-placeholder warning the reconciler emits does not exist here.
     */
    public record Table(String id, @DefaultValue List<String> keyColumns,
            @DefaultValue Map<String, String> sourceOptions) {

        // NO 2-arg convenience constructor. One was added to keep older call sites compiling and it
        // broke binding outright: Spring's value-object binder needs an unambiguous constructor for a
        // record, so with two it bound nothing and reported every property "left unbound" — a failure
        // that compiles clean and only appears when a real context starts. Call sites pass Map.of().

        TableSpec toSpec() {
            // The 4-arg constructor with the schema trick, because there is no
            // TableSpec.of(id, keys, options) overload and keyOnlySchema is private — the same line the
            // metadata reconciler writes.
            return new TableSpec(id, keyColumns, TableSpec.of(id, keyColumns).schema(), sourceOptions);
        }
    }
}
