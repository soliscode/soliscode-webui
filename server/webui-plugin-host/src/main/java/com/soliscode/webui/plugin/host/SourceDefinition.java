package com.soliscode.webui.plugin.host;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.datasource.spi.TableSpec;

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
 */
public record SourceDefinition(String sourceId, String pluginId, Map<String, String> config,
        List<TableSpec> tables, ThrottleConfig throttle) {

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

    /** A source with no inbound throttle — the default for callers that don't configure one. */
    public SourceDefinition(final String source, final String plugin, final Map<String, String> pluginConfig,
            final List<TableSpec> served) {
        this(source, plugin, pluginConfig, served, ThrottleConfig.unlimited());
    }
}
