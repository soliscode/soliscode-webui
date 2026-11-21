/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import org.jspecify.annotations.Nullable;

/**
 * Thrown when plugin discovery fails in a way that must stop startup loudly rather than silently skip a
 * plugin (plugin-host.md §Discovery): an unreadable/duplicate jar, a missing or unparseable
 * {@code SolisCode-SPI-Version} manifest header, an SPI-incompatible plugin, or two jars declaring the
 * same {@code pluginId}. A misconfigured plugin set is an operator error surfaced at boot, not at first
 * use.
 */
public final class PluginLoadException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * A failure with no underlying cause.
     *
     * @param message what failed, naming the plugin or jar
     */
    public PluginLoadException(final String message) {
        super(message);
    }

    /**
     * A failure caused by another.
     *
     * @param message what failed
     * @param cause the underlying failure, or null when there is none to report (a plugin constructor's
     *              {@code InvocationTargetException} can carry a null target)
     */
    public PluginLoadException(final String message, final @Nullable Throwable cause) {
        super(message, cause);
    }
}
