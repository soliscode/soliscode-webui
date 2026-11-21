/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import java.lang.reflect.InvocationTargetException;

import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.plugin.host.call.PluginCall;

/**
 * One discovered plugin: its descriptor and the class that provides it.
 *
 * <p><strong>One class, however many roles it fills</strong> (ADR-0029 §8). Service files are per
 * interface, so a class listed in both would be constructed TWICE by {@code ServiceLoader} — two
 * objects over one connection pool, two {@code init}/{@code start}/{@code stop} sequences, and a
 * {@code stop()} on one leaving the other live. {@link PluginDiscovery} groups providers by class
 * before instantiating anything, so this holds a single {@code pluginClass}.
 *
 * <p>The roles are read off the CLASS, not off a pair of flags a caller could pass in wrong: the SPI
 * interfaces are parent-pinned ({@link ChildFirstClassLoader}), so {@code isAssignableFrom} sees the
 * same {@code Class} objects the host does, whichever loader defined the plugin.
 *
 * @param descriptor what the plugin says it is, including an SPI version PER interface
 * @param pluginClass the provider class, instantiated once however many roles it fills
 */
public record DiscoveredPlugin(PluginDescriptor descriptor, Class<? extends Plugin> pluginClass) {

    /**
     * The plugin's id, as source definitions name it.
     *
     * @return the descriptor's {@code pluginId}
     */
    public String pluginId() {
        return descriptor.pluginId();
    }

    /**
     * Whether {@link #pluginClass()} implements the data-source SPI.
     *
     * @return true when the class is a {@link DataSourcePlugin}
     */
    public boolean servesData() {
        return DataSourcePlugin.class.isAssignableFrom(pluginClass);
    }

    /**
     * Whether {@link #pluginClass()} implements the action SPI.
     *
     * @return true when the class is an {@link ActionPlugin}
     */
    public boolean servesActions() {
        return ActionPlugin.class.isAssignableFrom(pluginClass);
    }

    /**
     * A fresh, uninitialized instance (the host calls {@code init → start}).
     *
     * <p>Typed to {@link Plugin} because that is what every discovered class is; a caller that needs a
     * role narrows with {@link #asDataSource()} or {@link #asAction()}, which fail at the mismatch
     * rather than throwing a {@code ClassCastException} somewhere further from the cause.
     *
     * @return a new instance, built by the public no-arg constructor under the plugin's own loader
     * @throws PluginLoadException when the class has no accessible no-arg constructor or the constructor
     *                             throws
     */
    public Plugin newInstance() {
        return construct(pluginClass, pluginId());
    }

    /**
     * A new instance as a data source, or a loud failure if this plugin is not one.
     *
     * @return a new, uninitialized instance
     * @throws PluginLoadException when the plugin is not a {@link DataSourcePlugin}, or construction fails
     */
    public DataSourcePlugin asDataSource() {
        if (!servesData()) {
            throw new PluginLoadException(
                    "plugin " + pluginId() + " (" + pluginClass.getName()
                            + ") does not implement DataSourcePlugin");
        }
        return (DataSourcePlugin) newInstance();
    }

    /**
     * A new instance as an action servicer, or a loud failure if this plugin is not one.
     *
     * @return a new, uninitialized instance
     * @throws PluginLoadException when the plugin is not an {@link ActionPlugin}, or construction fails
     */
    public ActionPlugin asAction() {
        if (!servesActions()) {
            throw new PluginLoadException(
                    "plugin " + pluginId() + " (" + pluginClass.getName()
                            + ") does not implement ActionPlugin");
        }
        return (ActionPlugin) newInstance();
    }

    /**
     * Construct a plugin the one way the host ever constructs one: the public no-arg constructor.
     *
     * <p>Discovery's probe goes through here too, so the object that answers {@code descriptor()} at
     * boot is built exactly like the instances that later serve traffic — a {@code ServiceLoader}
     * provider method would otherwise make the probe and the real instances different objects.
     *
     * @param label how to name the plugin in a failure — its id once known, its class before that
     */
    static Plugin construct(final Class<? extends Plugin> type, final String label) {
        // Under the plugin's own loader (#221): a constructor is plugin code, and one that touches a
        // class from its own jar would otherwise run with the host's loader installed. A scope rather
        // than PluginCall.call, because the catches below are the diagnostics and they stay verbatim.
        try (PluginCall.Scope scope = PluginCall.scope(type.getClassLoader())) {
            return type.getDeclaredConstructor().newInstance();
        } catch (final InstantiationException | IllegalAccessException | NoSuchMethodException e) {
            throw new PluginLoadException(
                    "plugin " + label + " (" + type.getName()
                            + ") must have a public no-arg constructor", e);
        } catch (final InvocationTargetException e) {
            throw new PluginLoadException("constructing plugin " + label + " threw", e.getCause());
        }
    }
}
