package com.soliscode.webui.plugin.host.discovery;

import java.lang.reflect.InvocationTargetException;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.PluginDescriptor;

/**
 * A plugin class found by {@link PluginDiscovery}, ready to instantiate per source. Discovery
 * constructs one probe instance to read the {@linkplain #descriptor() descriptor}; the host then makes a
 * fresh instance for each source definition (one plugin class → many sources, one instance per source —
 * plugin-host.md §Source instantiation) via {@link #newInstance()}.
 *
 * @param descriptor  the plugin's self-described identity, versions, and capabilities
 * @param pluginClass the loaded plugin class, owned by its isolated child-first classloader
 */
public record DiscoveredPlugin(PluginDescriptor descriptor, Class<? extends DataSourcePlugin> pluginClass) {

    /** Convenience for {@code descriptor().pluginId()}. */
    public String pluginId() {
        return descriptor.pluginId();
    }

    /** A fresh, uninitialized plugin instance (the host calls {@code init → start}). */
    public DataSourcePlugin newInstance() {
        try {
            return pluginClass.getDeclaredConstructor().newInstance();
        } catch (final InstantiationException | IllegalAccessException | NoSuchMethodException e) {
            throw new PluginLoadException(
                    "plugin " + pluginId() + " (" + pluginClass.getName()
                            + ") must have a public no-arg constructor", e);
        } catch (final InvocationTargetException e) {
            throw new PluginLoadException(
                    "constructing plugin " + pluginId() + " threw", e.getCause());
        }
    }
}
