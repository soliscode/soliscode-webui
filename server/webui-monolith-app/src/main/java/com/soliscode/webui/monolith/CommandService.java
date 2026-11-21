/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Objects;

import com.soliscode.webui.command.CommandAdmission;
import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.command.CommandContext;
import com.soliscode.webui.command.CommandFrame;
import com.soliscode.webui.command.CommandRouter;
import com.soliscode.webui.command.SystemDeadlineScheduler;
import com.soliscode.webui.plugin.host.CommandBridge;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.Transport;

/**
 * The monolith's command path wired end to end (command-router.md): the UI-server-side
 * {@link CommandRouter} and the adapter-side {@link CommandBridge} over one in-process
 * {@link Transport}. A submitted command flows router → transport → bridge → plugin {@code execute} →
 * reply → router → terminal event, all in this JVM. The compiled {@link CommandCatalog} is swapped
 * atomically when metadata activates ({@link #activate}).
 */
public final class CommandService implements AutoCloseable {

    /** The monolith's single adapter group; the bridge serves command requests for it. */
    public static final String ADAPTER_GROUP = "monolith";

    private static final System.Logger LOG = System.getLogger(CommandService.class.getName());

    /**
     * Re-reads a table's held scopes for a successful command's {@code refreshes} (#316; in the monolith
     * {@code DefaultPluginHost::invalidateTable}). Called on the plugin's reply thread: no monitor.
     */
    @FunctionalInterface
    public interface TableRefresher {
        /**
         * Re-read every held scope of one table. A RuntimeException thrown here is logged by the service and does
         * not stop the command's other tables from refreshing.
         *
         * @param sourceId the data source that serves the table, as bound onto the command at submit
         * @param tableId the table within that source
         */
        void refresh(String sourceId, String tableId);
    }

    private final SystemDeadlineScheduler scheduler = new SystemDeadlineScheduler();
    private final CommandBridge bridge;
    private final CommandRouter router;
    private final TableRefresher refresher;

    /**
     * {@code tableRefresher} is required, not defaulted: a no-op default is how the refresh would be
     * dropped silently by a call site that never heard of it. A caller with no host passes one explicitly.
     *
     * @param transport the in-process transport the router submits on and the bridge serves
     * @param resolver finds the active plugin that answers a command for a source
     * @param catalog the compiled command catalog in force until the next {@link #activate}
     * @param audit captures each submission and records its outcome
     * @param tableRefresher re-reads the tables a successful command names in its {@code refreshes};
     *     must not be null
     */
    public CommandService(final Transport transport, final CommandBridge.SourceResolver resolver,
            final CommandCatalog catalog, final CommandAudit audit, final TableRefresher tableRefresher) {
        this.refresher = Objects.requireNonNull(tableRefresher, "tableRefresher");
        this.router = new CommandRouter(catalog, transport.commandClient(), CommandAdmission.ALLOW_ALL,
                audit, scheduler);
        this.bridge = new CommandBridge(transport, ADAPTER_GROUP, resolver, this::refreshFor);
    }

    /**
     * The monolith's wiring: commands run on {@code host}'s active plugins, and a successful command's
     * {@code refreshes} re-read {@code host}'s tables (#316). The one place that pairs the two, so the test
     * that drives a refresh end to end ({@code CommandRefreshIntegrationTest}) drives the wiring the
     * backend boots with.
     *
     * @param transport the in-process transport the router submits on and the bridge serves
     * @param host the plugin host whose active plugins run commands and whose tables are refreshed
     * @param catalog the compiled command catalog in force until the next {@link #activate}
     * @param audit captures each submission and records its outcome
     * @return a command service wired to {@code host}
     */
    public static CommandService forHost(final Transport transport, final DefaultPluginHost host,
            final CommandCatalog catalog, final CommandAudit audit) {
        return new CommandService(transport, host::activePlugin, catalog, audit, host::invalidateTable);
    }

    /**
     * A command's result was emitted: re-read the tables it named when it was SUBMITTED, which the router
     * bound onto the envelope (command-router.md §Refresh on success, "Bound at submit"). Not a catalog
     * lookup: an activation while the command was in flight may have removed or changed it, and a table
     * with no cadence would then never show the effect.
     */
    private void refreshFor(final CommandEnvelope envelope) {
        for (final CommandEnvelope.TableRef table : envelope.refreshes()) {
            LOG.log(System.Logger.Level.DEBUG, () -> "command " + envelope.commandId() + " refreshes "
                    + table.sourceId() + "/" + table.tableId());
            try {
                refresher.refresh(table.sourceId(), table.tableId());
            } catch (final RuntimeException e) {             // one table's failure must not skip the next
                LOG.log(System.Logger.Level.WARNING, () -> "command " + envelope.commandId() + " could not refresh "
                        + table.sourceId() + "/" + table.tableId(), e);
            }
        }
    }

    /**
     * Submit a command for the full ACK→RESULT/REJECT/TIMEOUT lifecycle.
     *
     * @param context the submitting session's identity, roles and outbound sink, where the lifecycle
     *     events are delivered
     * @param frame the decoded COMMAND submission
     */
    public void submit(final CommandContext context, final CommandFrame frame) {
        router.submit(context, frame);
    }

    /**
     * The catalog currently in force. Read live rather than snapshotted, so a caller resolving a
     * command (e.g. {@link PluginActionParamsService}) sees the same document the router would route
     * it against — activation swaps this underneath both.
     *
     * @return the router's current catalog
     */
    public CommandCatalog catalog() {
        return router.catalog();
    }

    /**
     * Swap the compiled catalog when a new metadata version activates.
     *
     * @param catalog the newly compiled catalog; commands already in flight keep the form they were
     *     compiled with
     */
    public void activate(final CommandCatalog catalog) {
        router.activate(catalog);
    }

    @Override
    public void close() {
        router.close();
        bridge.close();
        scheduler.close();
    }
}
