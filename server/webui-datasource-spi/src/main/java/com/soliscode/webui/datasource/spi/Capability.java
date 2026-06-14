package com.soliscode.webui.datasource.spi;

/**
 * Interaction shapes a {@link DataSourcePlugin} can host (ADR-0009). A plugin declares its
 * supported capabilities in its {@link PluginDescriptor}; the host routes only declared
 * capabilities, and metadata referencing an undeclared one is rejected at publish time.
 *
 * <p>M1.5 implements {@link #SUBSCRIBE}; {@link #QUERY} and {@link #COMMAND} arrive with the
 * Plugin Host (plugin-spi.md, M3/M5) as default methods on {@link DataSourcePlugin}.
 */
public enum Capability {
    /** Streaming subscription: the plugin pushes keyed records to a listener. */
    SUBSCRIBE,
    /** On-demand, paged query. */
    QUERY,
    /** Command execution with an ack/result lifecycle (L4/L5). */
    COMMAND
}
