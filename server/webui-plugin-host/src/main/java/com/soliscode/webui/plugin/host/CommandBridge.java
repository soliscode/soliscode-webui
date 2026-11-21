/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.lang.System.Logger.Level;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.plugin.host.call.PluginCall;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandReply;
import com.soliscode.webui.transport.spi.Transport;

/**
 * Bridges a routed command from the transport to the owning plugin on the adapter tier (command-router.md;
 * plugin-host.md). It registers a {@code commandServer} for an adapter group; for each
 * {@link CommandEnvelope} it resolves the active plugin for the envelope's source, invokes
 * {@code execute(CommandRequest, CommandCallback)}, and emits exactly one {@link CommandReply} back. A
 * missing/unelected source, a source without the COMMAND capability, a plugin that throws (any
 * {@link Throwable}), and a malformed reply all produce a single typed reject — a faulty plugin can never
 * wedge the command bus or leave a command unanswered here. The router's deadline covers a plugin that
 * never replies, so the bridge keeps no timer of its own.
 *
 * <p>When the emitted terminal is a {@link CommandReply.Result}, the bridge then runs its
 * {@link SuccessHook} (#316, command-router.md §Refresh on success): after the emit, in a {@code finally}
 * so a throwing reply consumer does not skip it, and contained, so a throwing hook never reaches the
 * reply, the plugin or the bus. Only the reply the bridge emitted decides: a reject, an internal reject
 * (a malformed result, a plugin fault) and a terminal call that lost never run it.
 */
public final class CommandBridge implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(CommandBridge.class.getName());

    /** Resolves the currently-active plugin for a source id (e.g. {@code DefaultPluginHost::activePlugin}). */
    @FunctionalInterface
    public interface SourceResolver {
        /**
         * Looks up the plugin instance that should answer a command now.
         *
         * @param sourceId the configured source the command's envelope names
         * @return the running, elected plugin for that source, or empty when there is none (unknown,
         *         restarting, or not the leader), which the bridge answers with {@code SOURCE_UNAVAILABLE}
         */
        Optional<Plugin> activePlugin(String sourceId);
    }

    /**
     * Told when a command's emitted terminal is a {@link CommandReply.Result} (#316). It runs on the
     * thread that answered the command, so it must take no lock a reconcile holds across plugin calls.
     */
    @FunctionalInterface
    public interface SuccessHook {
        /**
         * Called once after the bridge emitted a {@link CommandReply.Result} for a command. A throw is
         * caught and logged by the bridge.
         *
         * @param envelope the command that succeeded, as routed to the bridge
         */
        void succeeded(CommandEnvelope envelope);
    }

    private final AutoCloseable server;

    /**
     * Registers the bridge as the {@code commandServer} for {@code adapterGroup}, with no success hook.
     *
     * @param transport    the bus the routed commands arrive on and the replies go back over
     * @param adapterGroup the adapter group whose commands this bridge serves
     * @param resolver     finds the active plugin for each command's source
     */
    public CommandBridge(final Transport transport, final String adapterGroup, final SourceResolver resolver) {
        this(transport, adapterGroup, resolver, envelope -> { });
    }

    /**
     * Registers the bridge as the {@code commandServer} for {@code adapterGroup}; the registration is
     * held until {@link #close()}.
     *
     * @param transport    the bus the routed commands arrive on and the replies go back over
     * @param adapterGroup the adapter group whose commands this bridge serves
     * @param resolver     finds the active plugin for each command's source
     * @param onResult     run after each emitted {@link CommandReply.Result}; must not be null
     */
    public CommandBridge(final Transport transport, final String adapterGroup, final SourceResolver resolver,
            final SuccessHook onResult) {
        Objects.requireNonNull(onResult, "onResult");
        this.server = transport.commandServer(adapterGroup,
                (envelope, reply) -> dispatch(envelope, resolver, reply, onResult));
    }

    private static void dispatch(final CommandEnvelope envelope, final SourceResolver resolver,
            final Consumer<CommandReply> sink, final SuccessHook onResult) {
        final Consumer<CommandReply> reply = event -> {
            try {
                sink.accept(event);
            } finally {
                if (event instanceof CommandReply.Result) {
                    succeeded(onResult, envelope);
                }
            }
        };
        final AtomicBoolean replied = new AtomicBoolean();
        final Optional<Plugin> resolved;
        try {
            resolved = resolver.activePlugin(envelope.sourceId());
        } catch (final Throwable t) {                       // a faulty host resolver must not wedge the bus
            LOG.log(Level.WARNING, () -> "command source resolution failed for " + envelope.sourceId(), t);
            emit(replied, reply, internal(envelope));
            return;
        }
        if (resolved.isEmpty()) {
            emit(replied, reply, reject(envelope, "SOURCE_UNAVAILABLE",
                    "no running source '" + envelope.sourceId() + "'"));
            return;
        }
        final Plugin plugin = resolved.get();
        final CommandCallback callback = new CommandCallback() {
            @Override
            public void ack() {
                // plugin-level acceptance; the router's ACK is emitted at hand-off, so this is informational
            }

            @Override
            public void result(final FieldMap payload) {
                build(() -> new CommandReply.Result(envelope.routeId(), payload));
            }

            @Override
            public void reject(final String code, final String message, final List<FieldError> fieldErrors) {
                build(() -> new CommandReply.Reject(envelope.routeId(), code, message, fieldErrors.stream()
                        .map(e -> new CommandReply.CommandFieldError(e.field(), e.message())).toList()));
            }

            // The INBOUND edge for commands (#221): a plugin calls this from a thread carrying the
            // plugin's loader, and everything from here is host code — reply building and the bus
            // emit. One place covers both terminals; `ack()` runs no host code at all.
            private void build(final Supplier<CommandReply> builder) {
                try (PluginCall.Scope host = PluginCall.hostScope()) {
                    buildUnderHostLoader(builder);
                }
            }

            private void buildUnderHostLoader(final Supplier<CommandReply> builder) {
                final CommandReply built;
                try {
                    built = builder.get();                  // build BEFORE claiming the terminal
                } catch (final RuntimeException e) {
                    LOG.log(Level.WARNING, () -> "malformed command reply for route " + envelope.routeId(), e);
                    emit(replied, reply, internal(envelope));
                    return;
                }
                emit(replied, reply, built);
            }
        };
        try {
            // ELIGIBILITY, one instance, one method (ADR-0029 §8). `execute` lives on `Plugin`, so
            // every configured instance HAS it — which is exactly why declaring it cannot be the same
            // thing as being allowed to serve it. Implementing `ActionPlugin` IS the declaration;
            // a data source still declares `Capability.COMMAND`. Anything else never reaches the
            // plugin's default, which would throw and read as a plugin fault rather than a config one.
            if (!(plugin instanceof ActionPlugin)
                    && !PluginCall.call(plugin, plugin::descriptor).supports(Capability.COMMAND)) {
                emit(replied, reply, reject(envelope, "UNSUPPORTED",
                        "source '" + envelope.sourceId() + "' does not support commands"));
                return;
            }
            final CommandRequest request = new CommandRequest(envelope.commandId(), envelope.routeId(),
                    envelope.params(), envelope.traceContext(), envelope.timeout());
            PluginCall.run(plugin, () -> plugin.execute(request, callback));
        } catch (final Throwable t) {                       // descriptor()/execute() faults are contained
            LOG.log(Level.WARNING, () -> "command execution failed for route " + envelope.routeId(), t);
            emit(replied, reply, internal(envelope));
        }
    }

    private static void succeeded(final SuccessHook onResult, final CommandEnvelope envelope) {
        try {
            onResult.succeeded(envelope);
        } catch (final Throwable t) {                       // the reply is out; nothing may undo or block it
            LOG.log(Level.WARNING, () -> "command success hook failed for route " + envelope.routeId(), t);
        }
    }

    private static void emit(final AtomicBoolean replied, final Consumer<CommandReply> reply,
            final CommandReply event) {
        if (replied.compareAndSet(false, true)) {
            reply.accept(event);
        }
    }

    private static CommandReply internal(final CommandEnvelope envelope) {
        return reject(envelope, "INTERNAL", "command execution failed");
    }

    private static CommandReply reject(final CommandEnvelope envelope, final String code, final String message) {
        return new CommandReply.Reject(envelope.routeId(), code, message, List.of());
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
