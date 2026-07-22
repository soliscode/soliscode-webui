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

    /**
     * Called once before {@link #start()} with host services. The context is valid from this call until
     * {@link #stop()} is invoked; the plugin must not use it from a callback that could still run after
     * stop() (an in-flight run delivers to its listener, not the context).
     */
    void init(PluginContext ctx);

    /** Begins serving; after this the host may invoke declared capabilities. */
    void start();

    /**
     * Stops serving and releases resources. Idempotent; the host enforces a deadline.
     *
     * <p>stop() cancels future work and must cease delivery <em>promptly</em>, but need not be
     * synchronous with respect to an <em>already in-flight</em> callback: a scheduled run that has begun
     * may complete after stop() returns (see {@link ScheduledHandle#cancel()}). This is deliberate — the
     * host runs stop() fire-and-forget so a wedged plugin can't stall supervision, and uses listener
     * fencing as the strict cutoff. A caller that needs "no callback after this point" must fence the
     * listener, not rely on stop() alone.
     */
    void stop();

    /** Cheap, non-blocking health for host polling; safe to call concurrently with anything. */
    HealthStatus health();

    /**
     * Adopt a live config change without a restart (ADR-0021 / O7). The host calls this — while the plugin
     * is running — only when a source's config changes and every changed key is in
     * {@link PluginDescriptor#patchableConfigKeys()}; {@code newConfig} carries the full, current config
     * (the same view {@link PluginContext#config()} would return on a restart). Apply the patchable values
     * to internal state; must be non-blocking (like {@link #health()}). The default is a no-op, so a plugin
     * that declares no patchable keys never sees this call.
     */
    default void reconfigure(final Config newConfig) {
        // No-op: plugins declaring patchable keys override this to apply them live.
    }

    /**
     * Capability {@link Capability#SUBSCRIBE}: stream {@code table}'s records to {@code listener}
     * until the returned {@link Subscription} is closed.
     */
    default Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        throw new UnsupportedOperationException(
                "SUBSCRIBE not supported by plugin " + descriptor().pluginId());
    }

    /**
     * Capability {@link Capability#SUBSCRIBE}: a point-in-time snapshot of {@code table} consistent with
     * what this plugin has already streamed (see {@link SnapshotResult}). A SUBSCRIBE plugin should
     * implement this so the host can seed late subscribers directly; if it does not, the host falls back
     * to its own snapshot cache of the live stream (plugin-host.md).
     */
    default SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        throw new UnsupportedOperationException(
                "snapshot not supported by plugin " + descriptor().pluginId());
    }

    /**
     * Capability {@link Capability#QUERY}: run a paged, on-demand query, returning a {@link QueryCursor}.
     */
    default QueryCursor query(final QuerySpec spec) {
        throw new UnsupportedOperationException(
                "QUERY not supported by plugin " + descriptor().pluginId());
    }

    /**
     * Capability {@link Capability#COMMAND}: execute a command, replying through {@code callback}
     * exactly once (terminal) per its contract.
     */
    default void execute(final CommandRequest command, final CommandCallback callback) {
        throw new UnsupportedOperationException(
                "COMMAND not supported by plugin " + descriptor().pluginId());
    }
}
