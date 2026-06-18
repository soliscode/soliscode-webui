package com.soliscode.webui.plugin.host;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandReply;
import com.soliscode.webui.transport.spi.Transport;

/**
 * Bridges a routed command from the transport to the owning plugin on the adapter tier (command-router.md;
 * plugin-host.md). It registers a {@code commandServer} for an adapter group; for each
 * {@link CommandEnvelope} it resolves the active plugin for the envelope's source, invokes
 * {@code execute(CommandRequest, CommandCallback)}, and emits exactly one {@link CommandReply} back. A
 * missing/unelected source, a source without the COMMAND capability, or a plugin that throws all produce a
 * single typed reject — a faulty plugin can never wedge the command bus or leave a command unanswered here.
 */
public final class CommandBridge implements AutoCloseable {

    /** Resolves the currently-active plugin for a source id (e.g. {@code DefaultPluginHost::activePlugin}). */
    @FunctionalInterface
    public interface SourceResolver {
        Optional<DataSourcePlugin> activePlugin(String sourceId);
    }

    private final AutoCloseable server;

    public CommandBridge(final Transport transport, final String adapterGroup, final SourceResolver resolver) {
        this.server = transport.commandServer(adapterGroup, (envelope, reply) -> dispatch(envelope, resolver, reply));
    }

    private static void dispatch(final CommandEnvelope envelope, final SourceResolver resolver,
            final Consumer<CommandReply> reply) {
        final Optional<DataSourcePlugin> resolved = resolver.activePlugin(envelope.sourceId());
        if (resolved.isEmpty()) {
            reply.accept(new CommandReply.Reject(envelope.routeId(), "SOURCE_UNAVAILABLE",
                    "no running source '" + envelope.sourceId() + "'", List.of()));
            return;
        }
        final DataSourcePlugin plugin = resolved.get();
        if (!plugin.descriptor().supports(Capability.COMMAND)) {
            reply.accept(new CommandReply.Reject(envelope.routeId(), "UNSUPPORTED",
                    "source '" + envelope.sourceId() + "' does not support commands", List.of()));
            return;
        }
        final CommandRequest request = new CommandRequest(envelope.commandId(), envelope.routeId(),
                envelope.params(), envelope.traceContext(), envelope.timeout());
        final AtomicBoolean replied = new AtomicBoolean();
        final CommandCallback callback = new CommandCallback() {
            @Override
            public void ack() {
                // plugin-level acceptance; the router's ACK is emitted at hand-off, so this is informational
            }

            @Override
            public void result(final FieldMap payload) {
                if (replied.compareAndSet(false, true)) {
                    reply.accept(new CommandReply.Result(envelope.routeId(), payload));
                }
            }

            @Override
            public void reject(final String code, final String message, final List<FieldError> fieldErrors) {
                if (replied.compareAndSet(false, true)) {
                    reply.accept(new CommandReply.Reject(envelope.routeId(), code, message, fieldErrors.stream()
                            .map(e -> new CommandReply.CommandFieldError(e.field(), e.message())).toList()));
                }
            }
        };
        try {
            plugin.execute(request, callback);
        } catch (final RuntimeException e) {
            if (replied.compareAndSet(false, true)) {
                reply.accept(new CommandReply.Reject(envelope.routeId(), "INTERNAL",
                        "command execution failed", List.of()));
            }
        }
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (final Exception ignored) {
            // best-effort
        }
    }
}
