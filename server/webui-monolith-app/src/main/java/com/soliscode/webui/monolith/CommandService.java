package com.soliscode.webui.monolith;

import com.soliscode.webui.command.CommandAdmission;
import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.command.CommandContext;
import com.soliscode.webui.command.CommandFrame;
import com.soliscode.webui.command.CommandRouter;
import com.soliscode.webui.command.SystemDeadlineScheduler;
import com.soliscode.webui.plugin.host.CommandBridge;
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

    private final SystemDeadlineScheduler scheduler = new SystemDeadlineScheduler();
    private final CommandBridge bridge;
    private final CommandRouter router;

    public CommandService(final Transport transport, final CommandBridge.SourceResolver resolver,
            final CommandCatalog catalog, final CommandAudit audit) {
        this.bridge = new CommandBridge(transport, ADAPTER_GROUP, resolver);
        this.router = new CommandRouter(catalog, transport.commandClient(), CommandAdmission.ALLOW_ALL,
                audit, scheduler);
    }

    /** Submit a command for the full ACK→RESULT/REJECT/TIMEOUT lifecycle. */
    public void submit(final CommandContext context, final CommandFrame frame) {
        router.submit(context, frame);
    }

    /**
     * The catalog currently in force. Read live rather than snapshotted, so a caller resolving a
     * command (e.g. {@link PluginActionParamsService}) sees the same document the router would route
     * it against — activation swaps this underneath both.
     */
    public CommandCatalog catalog() {
        return router.catalog();
    }

    /** Swap the compiled catalog when a new metadata version activates. */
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
