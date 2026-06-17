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
 */
public record SourceDefinition(String sourceId, String pluginId, Map<String, String> config,
        List<TableSpec> tables) {

    public SourceDefinition {
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(pluginId, "pluginId");
        config = Map.copyOf(Objects.requireNonNull(config, "config"));
        tables = List.copyOf(Objects.requireNonNull(tables, "tables"));
        if (sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (pluginId.isBlank()) {
            throw new IllegalArgumentException("pluginId must not be blank");
        }
    }
}
