package com.soliscode.webui.plugin.host.discovery;

/**
 * Thrown when plugin discovery fails in a way that must stop startup loudly rather than silently skip a
 * plugin (plugin-host.md §Discovery): an unreadable/duplicate jar, a missing or unparseable
 * {@code SolisCode-SPI-Version} manifest header, an SPI-incompatible plugin, or two jars declaring the
 * same {@code pluginId}. A misconfigured plugin set is an operator error surfaced at boot, not at first
 * use.
 */
public final class PluginLoadException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public PluginLoadException(final String message) {
        super(message);
    }

    public PluginLoadException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
