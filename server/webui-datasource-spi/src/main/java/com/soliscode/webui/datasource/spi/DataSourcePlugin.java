package com.soliscode.webui.datasource.spi;

import java.util.Optional;

import com.soliscode.webui.common.field.FieldMap;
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
 * Three methods are exempt and may be called concurrently with anything — including with each other,
 * and including {@link #refuseScope} during or after {@code stop}: {@link Plugin#health()},
 * {@link Plugin#stop()} and {@link #refuseScope}.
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
     * Capability {@link Capability#SUBSCRIBE}, scoped: stream the records of {@code table} that
     * {@code request}'s params select (ADR-0035 §2).
     *
     * <p><strong>The default delegates to the unscoped form, which is correct exactly where it is
     * honest</strong> — for a table that declares no params. A plugin whose tables do declare them
     * must override this, and must declare those param names in
     * {@link PluginDescriptor#supportedParams()}; the host refuses to start a source whose metadata
     * uses a param its plugin does not declare, at reconcile, naming both. Overriding without
     * honouring would be a lie the host cannot catch, which is what the TCK is for.
     *
     * @param table    the table to stream
     * @param request  the scope, plus a filter and row bound the plugin may honour or ignore
     * @param listener where records go
     */
    default Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
            final SubscriptionListener listener) {
        return subscribe(table, listener);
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
     * Why {@code params} is a scope this plugin cannot serve, or empty when it has nothing to say
     * (ADR-0035 §6, slice 8). Asked once, on the SUBSCRIBE path, so a refused scope becomes a
     * rejected subscription rather than a table that never fills.
     *
     * <p><strong>This is ADVISORY, and it is not the place a plugin enforces anything.</strong> The
     * name invites the opposite conclusion, so it is said here rather than in the host, where nobody
     * who could get it wrong would read it:
     *
     * <ul>
     *   <li>It is <strong>best-effort</strong>. The host abandons a slow answer on a deadline, treats
     *       a throw as no answer, and serves the subscription in both cases — because a plugin defect
     *       must not become a user-visible rejection of a legitimate subscription.</li>
     *   <li>It <strong>may not be called at all</strong>: not for a plugin that does not override it,
     *       not when no instance is live, and not in a deployment where this plugin runs in another
     *       process from the one serving sessions.</li>
     *   <li>It is <strong>never a substitute</strong> for confining on every read. A scope legitimate
     *       when it was opened can stop being so — a symlink is repointed, a root reconfigured — and
     *       nothing asks again. The read path is where a source is safe; this is where a user is
     *       told.</li>
     * </ul>
     *
     * <p><strong>The answer goes on the wire, so it is an information channel.</strong> A reason that
     * discriminates among refusals tells a caller something the refusal was supposed to withhold: if
     * "you may not read that" and "that does not exist" read differently, a caller learns what exists
     * where it may not look. Return ONE reason for every refusal of a kind, and log the detail.
     * Never render an exception or its cause — a {@code FileSystemException}'s message is the
     * absolute path it failed on. The host truncates what it gets to 256 characters.
     *
     * <p>May be called concurrently with {@link Plugin#stop()}; a plugin that cannot answer then
     * returns empty.
     *
     * @param table  the table being subscribed
     * @param params the scope, already checked against the table's declaration by the framework
     * @return the single client-visible reason, or empty for "nothing I can say against this"
     */
    default Optional<String> refuseScope(final TableSpec table, final FieldMap params) {
        return Optional.empty();
    }

    /**
     * Capability {@link Capability#QUERY}: run a paged, on-demand query, returning a {@link QueryCursor}.
     */
    default QueryCursor query(final QuerySpec spec) {
        throw new UnsupportedOperationException(
                "QUERY not supported by plugin " + descriptor().pluginId());
    }

}
