package com.soliscode.webui.datasource.spi;

import com.soliscode.webui.plugin.spi.Plugin;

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
 *
 * <p><strong>Lifecycle now lives on {@link Plugin}</strong> (ADR-0029 §8), so a plugin implementing
 * both this and {@code ActionPlugin} has exactly one. Extracting it is source- and binary-compatible:
 * an implementor still implements the same signatures, and a call site still resolves them.
 */
public interface DataSourcePlugin extends Plugin {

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

}
