/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.ingest.ThrottleConfig;

/**
 * A source the host should run: which plugin to instantiate, the (already env-resolved) config to pass
 * it, and the tables it serves (plugin-host.md §Source instantiation). One plugin class can back many
 * sources; the host makes one instance per {@code SourceDefinition}.
 *
 * <p>The typed Metadata Service that produces these from an Application Definition lands later; for now
 * this is the minimal hand-built shape.
 *
 * @param sourceId unique id for this source instance
 * @param pluginId the plugin to run (resolved against the loaded registry)
 * @param config   plugin config (placeholders already resolved); defensively copied
 * @param tables   the tables this source serves; defensively copied
 * @param throttle the inbound-throttle policy (metadata {@code inboundThrottle}); null ⇒ unlimited
 * @param singleton whether this is a singleton-by-nature source — the host runs at most one active
 *                  instance across the adapter group, electing it via a {@code SourceLease}
 *                  (plugin-host.md §adapterGroup). False for naturally-partitioned sources, which run
 *                  on every member.
 */
public record SourceDefinition(String sourceId, String pluginId, Map<String, String> config,
        List<TableSpec> tables, ThrottleConfig throttle, boolean singleton) {

    /**
     * Copies {@code config} and {@code tables}, and defaults a null {@code throttle} to unlimited.
     *
     * @throws IllegalArgumentException when {@code sourceId} or {@code pluginId} is blank
     */
    public SourceDefinition {
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(pluginId, "pluginId");
        config = Map.copyOf(Objects.requireNonNull(config, "config"));
        tables = List.copyOf(Objects.requireNonNull(tables, "tables"));
        throttle = throttle == null ? ThrottleConfig.unlimited() : throttle;
        if (sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (pluginId.isBlank()) {
            throw new IllegalArgumentException("pluginId must not be blank");
        }
    }

    /**
     * A throttled source that runs on every member (not singleton).
     *
     * @param source         unique id for this source instance
     * @param plugin         the plugin to run (resolved against the loaded registry)
     * @param pluginConfig   plugin config (placeholders already resolved); defensively copied
     * @param served         the tables this source serves; defensively copied
     * @param throttleConfig the inbound-throttle policy; null ⇒ unlimited
     * @throws IllegalArgumentException when {@code source} or {@code plugin} is blank
     */
    public SourceDefinition(final String source, final String plugin, final Map<String, String> pluginConfig,
            final List<TableSpec> served, final ThrottleConfig throttleConfig) {
        this(source, plugin, pluginConfig, served, throttleConfig, false);
    }

    /**
     * A source with no inbound throttle, running on every member — the minimal default.
     *
     * @param source       unique id for this source instance
     * @param plugin       the plugin to run (resolved against the loaded registry)
     * @param pluginConfig plugin config (placeholders already resolved); defensively copied
     * @param served       the tables this source serves; defensively copied
     * @throws IllegalArgumentException when {@code source} or {@code plugin} is blank
     */
    public SourceDefinition(final String source, final String plugin, final Map<String, String> pluginConfig,
            final List<TableSpec> served) {
        this(source, plugin, pluginConfig, served, ThrottleConfig.unlimited(), false);
    }

    /**
     * A copy with the config replaced — the host's hot-patch of a source's config (ADR-0021 / O7).
     *
     * @param newConfig the replacement config; defensively copied
     * @return a definition equal to this one except for its config
     */
    public SourceDefinition withConfig(final Map<String, String> newConfig) {
        return new SourceDefinition(sourceId, pluginId, newConfig, tables, throttle, singleton);
    }
}
