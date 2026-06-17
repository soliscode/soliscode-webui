package com.soliscode.webui.plugin.host.discovery;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The immutable result of {@link PluginDiscovery}: the discovered plugins keyed by {@code pluginId}
 * (plugin-host.md §Discovery). The host resolves a source definition's {@code plugin} reference to a
 * {@link DiscoveredPlugin} here, then instantiates one plugin per source.
 */
public final class PluginRegistry {

    private final Map<String, DiscoveredPlugin> byId;

    PluginRegistry(final Map<String, DiscoveredPlugin> discovered) {
        // Preserve discovery order for stable status/iteration; the map is already duplicate-checked.
        this.byId = new LinkedHashMap<>(discovered);
    }

    /**
     * Build a registry from a known set of plugins — for embedding a plugin directly, or tests that
     * bypass jar discovery. Duplicate {@code pluginId}s fail loudly, as in discovery.
     */
    public static PluginRegistry of(final Collection<DiscoveredPlugin> plugins) {
        final Map<String, DiscoveredPlugin> byId = new LinkedHashMap<>();
        for (final DiscoveredPlugin plugin : plugins) {
            if (byId.putIfAbsent(plugin.pluginId(), plugin) != null) {
                throw new PluginLoadException("duplicate pluginId '" + plugin.pluginId() + "'");
            }
        }
        return new PluginRegistry(byId);
    }

    public Optional<DiscoveredPlugin> find(final String pluginId) {
        return Optional.ofNullable(byId.get(pluginId));
    }

    public boolean contains(final String pluginId) {
        return byId.containsKey(pluginId);
    }

    /** All discovered plugins, in discovery order. */
    public Collection<DiscoveredPlugin> all() {
        return List.copyOf(byId.values());
    }

    public int size() {
        return byId.size();
    }
}
