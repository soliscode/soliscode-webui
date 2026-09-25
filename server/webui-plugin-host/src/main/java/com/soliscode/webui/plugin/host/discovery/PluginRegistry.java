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

    /**
     * Bundled plugins plus discovered ones, bundled first, refusing a {@code pluginId} claimed by both.
     *
     * <p>Here rather than in the caller so the rule has one implementation and one message. Today the
     * monolith is its only caller — the adapter reaches discovery by its own route with its own policy
     * (replace, nothing bundled) — so this is placement for the second host rather than a claim that one
     * already exists.
     *
     * <p><strong>The argument order carries meaning and the types do not enforce it.</strong> Swap them and
     * the refusal confidently tells an operator their jar "is bundled with this server".
     *
     * <p>The message names <strong>which side each id came from</strong>. {@link #of} says only
     * {@code duplicate pluginId 'x'}, which is enough when an operator controls both sides — and is not
     * here: they control the directory and not the bundled set, so "duplicate" alone leaves them
     * looking for a second jar that does not exist.
     *
     * @throws PluginLoadException if any {@code pluginId} appears on both sides
     */
    public static PluginRegistry merge(final PluginRegistry bundled, final PluginRegistry discovered) {
        final Map<String, DiscoveredPlugin> byId = new LinkedHashMap<>();
        for (final DiscoveredPlugin plugin : bundled.all()) {
            byId.put(plugin.pluginId(), plugin);
        }
        for (final DiscoveredPlugin plugin : discovered.all()) {
            if (byId.putIfAbsent(plugin.pluginId(), plugin) != null) {
                throw new PluginLoadException("plugin '" + plugin.pluginId() + "' is bundled with this "
                        + "server and also supplied as a jar in the plugin directory; the bundled one "
                        + "cannot be replaced, so remove the jar");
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
