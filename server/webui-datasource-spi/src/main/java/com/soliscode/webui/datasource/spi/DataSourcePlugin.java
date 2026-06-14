package com.soliscode.webui.datasource.spi;

/**
 * The unified, capability-based contract between the framework and data-source plugins (ADR-0009,
 * plugin-spi.md). One interface family covers streaming subscribe, on-demand query, and command
 * execution; a plugin declares which it supports via {@link #descriptor()} and the host invokes only
 * declared capabilities. Unsupported capability methods default to throwing, so partial plugins stay
 * small.
 *
 * <p>Lifecycle is strictly {@code init → start → (serve) → stop}. {@code init} receives the
 * {@link PluginContext}, valid until {@code stop} returns; {@code stop} is idempotent and bounded.
 *
 * <p>M1.5 defines the SUBSCRIBE slice; QUERY and COMMAND capabilities are added here as default
 * methods with the Plugin Host (M3/M5).
 */
public interface DataSourcePlugin {

    PluginDescriptor descriptor();

    /** Called once before {@link #start()} with host services; the context is valid until stop. */
    void init(PluginContext ctx);

    /** Begins serving; after this the host may invoke declared capabilities. */
    void start();

    /** Stops serving and releases resources. Idempotent; the host enforces a deadline. */
    void stop();

    /** Cheap, non-blocking health for host polling; safe to call concurrently with anything. */
    HealthStatus health();

    /**
     * Capability {@link Capability#SUBSCRIBE}: stream {@code table}'s records to {@code listener}
     * until the returned {@link Subscription} is closed.
     */
    default Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        throw new UnsupportedOperationException(
                "SUBSCRIBE not supported by plugin " + descriptor().pluginId());
    }
}
