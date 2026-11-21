/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandHandler;
import com.soliscode.webui.transport.spi.CommandReply;
import com.soliscode.webui.transport.spi.CommandServer;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The bridge's success hook (#316, command-router.md §Refresh on success): it runs once, after a
 * {@code Result} is emitted, and for nothing else; it cannot undo or block the reply, and a throwing reply
 * consumer cannot skip it.
 *
 * <p>A stub transport hands the test the bridge's own handler, so each case is one synchronous call with
 * a reply sink the test controls (the in-process bus would hide a throwing consumer behind its executor).
 */
final class CommandBridgeSuccessHookTest {

    private final AtomicInteger hooked = new AtomicInteger();
    private final List<CommandReply> replies = new ArrayList<>();

    /** Dispatch one command to an action plugin behaving as {@code behavior}; return the replies emitted. */
    private List<CommandReply> dispatch(final BiConsumer<CommandRequest, CommandCallback> behavior,
            final CommandBridge.SuccessHook hook, final Consumer<CommandReply> sink) {
        final CapturingTransport transport = new CapturingTransport();
        try (CommandBridge bridge = new CommandBridge(transport.proxy, "grp",
                sourceId -> Optional.of(new Action(behavior)), hook)) {
            transport.handler.handle(new CommandEnvelope("cmd.start-run", "src.admin", UUID.randomUUID(), 1L,
                    "sess", FieldMap.empty(), Map.of(), Duration.ofSeconds(5), List.of()), sink);
        }
        return replies;
    }

    private List<CommandReply> dispatch(final BiConsumer<CommandRequest, CommandCallback> behavior) {
        return dispatch(behavior, envelope -> hooked.incrementAndGet(), replies::add);
    }

    private static FieldMap ok() {
        return FieldMap.builder().string("ok", "yes").build();
    }

    @Test
    void aResultRunsTheHookOnceAfterTheReplyIsEmitted() {
        final List<String> order = new ArrayList<>();
        dispatch((request, callback) -> callback.result(ok()),
                envelope -> order.add("hook " + envelope.commandId()),
                reply -> order.add("reply " + reply.getClass().getSimpleName()));
        assertEquals(List.of("reply Result", "hook cmd.start-run"), order);
    }

    @Test
    void aRejectDoesNotRunTheHook() {
        dispatch((request, callback) -> callback.reject("BUSINESS", "no", List.of()));
        assertEquals(0, hooked.get());
        assertInstanceOf(CommandReply.Reject.class, replies.get(0));
    }

    @Test
    void aMalformedResultIsAnInternalRejectAndDoesNotRunTheHook() {
        dispatch((request, callback) -> callback.result(null));
        assertEquals("INTERNAL", assertInstanceOf(CommandReply.Reject.class, replies.get(0)).code());
        assertEquals(0, hooked.get());
    }

    @Test
    void aPluginFaultDoesNotRunTheHook() {
        dispatch((request, callback) -> {
            throw new IllegalStateException("boom");
        });
        assertEquals("INTERNAL", assertInstanceOf(CommandReply.Reject.class, replies.get(0)).code());
        assertEquals(0, hooked.get());
    }

    @Test
    void aSecondResultDoesNotRunTheHookAgain() {
        dispatch((request, callback) -> {
            callback.result(ok());
            callback.result(ok());
        });
        assertEquals(1, replies.size());
        assertEquals(1, hooked.get());
    }

    @Test
    void aResultThatLosesToAnEarlierRejectDoesNotRunTheHook() {
        dispatch((request, callback) -> {
            callback.reject("BUSINESS", "no", List.of());
            callback.result(ok());
        });
        assertEquals(1, replies.size());
        assertEquals(0, hooked.get());
    }

    @Test
    void aThrowAfterTheResultKeepsTheResultAndItsHook() {
        // The result won the terminal; the fault's INTERNAL reject loses, so the hook ran exactly once.
        dispatch((request, callback) -> {
            callback.result(ok());
            throw new IllegalStateException("after");
        });
        assertEquals(1, replies.size());
        assertInstanceOf(CommandReply.Result.class, replies.get(0));
        assertEquals(1, hooked.get());
    }

    @Test
    void aThrowingHookStillDeliversTheResultAndNeverReachesThePlugin() {
        final List<Throwable> seenByPlugin = new ArrayList<>();
        dispatch((request, callback) -> {
            try {
                callback.result(ok());
            } catch (final RuntimeException e) {
                seenByPlugin.add(e);
            }
        }, envelope -> {
            throw new IllegalStateException("hook");
        }, replies::add);
        assertEquals(1, replies.size());
        assertInstanceOf(CommandReply.Result.class, replies.get(0));
        assertEquals(List.of(), seenByPlugin, "the hook's throw is the host's problem, not the plugin's");
    }

    @Test
    void aThrowingReplyConsumerStillRunsTheHook() {
        // The throw reaches the plugin's callback, as it did before the hook existed; the hook runs anyway.
        dispatch((request, callback) -> assertThrows(IllegalStateException.class, () -> callback.result(ok())),
                envelope -> hooked.incrementAndGet(), reply -> {
                    throw new IllegalStateException("bus");
                });
        assertEquals(1, hooked.get());
    }

    /** A transport that hands the test the bridge's handler; any other call is a test bug. */
    private static final class CapturingTransport {
        private CommandHandler handler;
        private final Transport proxy = (Transport) Proxy.newProxyInstance(Transport.class.getClassLoader(),
                new Class<?>[] {Transport.class}, (self, method, args) -> {
                    if ("commandServer".equals(method.getName())) {
                        handler = (CommandHandler) args[1];
                        return (CommandServer) () -> { };
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /** An action plugin whose {@code execute} is the case's behaviour. */
    private static final class Action implements ActionPlugin {
        private final BiConsumer<CommandRequest, CommandCallback> behavior;

        private Action(final BiConsumer<CommandRequest, CommandCallback> commandBehavior) {
            this.behavior = commandBehavior;
        }

        @Override
        public PluginDescriptor descriptor() {
            return PluginDescriptor.forActions("test.action", Version.of(0, 1, 0), Version.of(0, 1, 0));
        }

        @Override
        public void init(final PluginContext context) {
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public HealthStatus health() {
            return HealthStatus.up();
        }

        @Override
        public void execute(final CommandRequest request, final CommandCallback callback) {
            behavior.accept(request, callback);
        }
    }
}
