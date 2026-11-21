/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Optional;

import com.soliscode.webui.common.field.FieldMap;

/**
 * The unified, capability-based contract between the framework and data-source plugins (ADR-0009,
 * plugin-spi.md). One interface family covers streaming subscribe, on-demand query, and command
 * execution; a plugin declares which it supports via {@link #descriptor()} and the host invokes only
 * declared capabilities. Unsupported capability methods default to throwing, so partial plugins stay
 * small.
 *
 * <p>Lifecycle is strictly {@code init → start → (serve) → stop}. {@code init} receives the
 * {@link PluginContext}, valid until {@code stop} returns; {@code stop} is idempotent and bounded.
 * Four methods are exempt and may be called concurrently with anything — including with each other,
 * and including during or after {@code stop}: {@link Plugin#health()}, {@link Plugin#stop()},
 * {@link #refuseScope} and {@link #scopeReleased}.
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
     *
     * <p>The legacy, unscoped form: the host calls the scoped overload instead.
     *
     * @param table    the table to stream
     * @param listener where records go
     * @return the open subscription; closing it stops delivery
     * @throws UnsupportedOperationException by default, naming the scoped overload to call instead
     */
    default Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        // Not "SUBSCRIBE not supported": a plugin that overrode only the SCOPED overload below reaches
        // here and DOES support SUBSCRIBE. The host never calls this form (SourceRuntime calls the
        // scoped one), so this is what an out-of-repo caller of the legacy signature sees.
        throw new UnsupportedOperationException("plugin " + descriptor().pluginId()
                + " does not serve the unscoped subscribe (declares " + descriptor().capabilities()
                + "); a scoped-only plugin must be called through"
                + " subscribe(TableSpec, SubscriptionRequest, SubscriptionListener)");
    }

    /**
     * Capability {@link Capability#SUBSCRIBE}, scoped: stream the records of {@code table} that
     * {@code request}'s params select (ADR-0035 §2).
     *
     * <p><strong>The default delegates to the unscoped form, which is correct exactly where it is
     * honest</strong> — for a table that declares no params. A plugin whose tables do declare them
     * must override this, and must declare those param names in
     * {@link PluginDescriptor#supportedParams()}; the host refuses to start a source whose metadata
     * uses a param its plugin does not declare, at reconcile, naming both.
     *
     * <p><strong>Overriding without honouring is caught, but only at ingest.</strong> The host compares
     * every row against the scope its stream was opened for and drops the ones that disagree
     * ({@code SourceIngestBridge.outOfScope}), so a source that ignores {@code request.params()} leaks
     * nothing — it is simply not served. What it does NOT get is a signal its author will see: the
     * symptom is a short panel and one log warning. The TCK's
     * {@code subscribedRowsBelongToTheScopeAskedFor} is that signal, in the plugin's own build.
     *
     * @param table    the table to stream
     * @param request  the scope, plus a filter and row bound the plugin may honour or ignore
     * @param listener where records go
     * @return the open subscription; closing it stops delivery
     */
    default Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
            final SubscriptionListener listener) {
        return subscribe(table, listener);
    }

    /**
     * A point-in-time snapshot of one scope of {@code table} (see {@link SnapshotResult}).
     *
     * <p>Two callers, which is why this is not labelled with one capability. Capability
     * {@link Capability#SNAPSHOT} makes it the whole of a PULL source's contract (ADR-0035 §4): the
     * framework drives it on the table's cadence, diffs the answer against what it holds, and the
     * plugin keeps no timer, no prior state and no diff of its own. Capability
     * {@link Capability#SUBSCRIBE} makes it the adjunct that seeds a late subscriber directly; a
     * plugin that does not implement it there falls back to the host's cache of the live stream.
     *
     * @param table   the table to snapshot
     * @param request the scope, plus the filter and row bound the snapshot must honour
     * @return the snapshot rows; the caller closes it
     * @throws UnsupportedOperationException by default, for a plugin that does not implement snapshots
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
     * That scope of {@code table} is no longer open — release anything held for it (ADR-0035 slice 9).
     *
     * <p>The counterpart to {@link PluginContext#invalidate}: a {@code snapshot} call tells a source a
     * scope opened, and until this existed nothing told it one had closed, so a source that watched
     * what was open accumulated one watch per scope ever visited. For a PUSH table the release is
     * already the close of the {@link Subscription} this plugin returned, so this is not called for
     * one; this is the pull path's equivalent.
     *
     * <p><strong>Make it idempotent, and safe after {@code stop()}.</strong> The host schedules this
     * rather than calling it inline — the release runs under a lock it will not hold across plugin
     * code — and the supervisor can deactivate in the gap, so it may land during or after
     * {@code stop()}. The host skips a call whose instance has been replaced; the same-instance window
     * it cannot close.
     *
     * <p><strong>It may also overlap an in-flight {@code snapshot} for the same scope</strong>, which
     * runs to completion through the release. So do not arm per-scope state inside {@code snapshot}
     * without re-checking that the scope is still yours, or a source will re-arm the very watch it was
     * just told to drop.
     *
     * <p>Not called at all on a plugin that does not override it, which is what keeps it free.
     *
     * @param table  the table whose scope was released
     * @param params the scope, as it was given to {@link #snapshot}
     */
    default void scopeReleased(final TableSpec table, final FieldMap params) {
        // Nothing held by default: a source that keeps no per-scope state has nothing to release.
    }

    /**
     * Capability {@link Capability#QUERY}: run a paged, on-demand query, returning a {@link QueryCursor}.
     *
     * @param spec the query to run, its bound parameters and its page size
     * @return a cursor over the query's result pages; the caller closes it
     * @throws UnsupportedOperationException by default, for a plugin that does not implement queries
     */
    default QueryCursor query(final QuerySpec spec) {
        throw new UnsupportedOperationException(
                "QUERY not supported by plugin " + descriptor().pluginId());
    }

}
