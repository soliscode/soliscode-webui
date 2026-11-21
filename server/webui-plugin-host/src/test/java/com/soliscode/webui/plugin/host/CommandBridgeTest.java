/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.CommandClient;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandReply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The command bridge: routes a transport command to the active plugin and replies, with typed rejects. */
class CommandBridgeTest {

    private final InProcTransport transport = new InProcTransport();

    private CommandReply roundTrip(final CommandBridge.SourceResolver resolver, final String sourceId)
            throws InterruptedException {
        try (CommandBridge bridge = new CommandBridge(transport, "grp", resolver)) {
            final List<CommandReply> replies = new CopyOnWriteArrayList<>();
            final CountDownLatch replied = new CountDownLatch(1);
            final CommandClient client = transport.commandClient();
            client.onReply(reply -> {
                replies.add(reply);
                replied.countDown();
            });
            final UUID routeId = UUID.randomUUID();
            client.send("grp", new CommandEnvelope("sim.ping", sourceId, routeId, 1L, "sess", FieldMap.empty(),
                    Map.of(), Duration.ofSeconds(5), List.of()));
            assertTrue(replied.await(5, TimeUnit.SECONDS), "a reply should arrive");
            return replies.get(0);
        }
    }

    @Test
    void routesToTheActivePluginAndRepliesResult() throws InterruptedException {
        final DataSourcePlugin plugin = new FakePlugin(Set.of(Capability.SUBSCRIBE, Capability.COMMAND),
                (request, callback) -> {
                    callback.ack();
                    callback.result(FieldMap.builder().string("echo", request.commandId()).build());
                });
        final CommandReply reply = roundTrip(
                sourceId -> sourceId.equals("src.x") ? Optional.of(plugin) : Optional.empty(), "src.x");
        final CommandReply.Result result = assertInstanceOf(CommandReply.Result.class, reply);
        assertEquals("sim.ping", result.payload().getString("echo"));
    }

    @Test
    void rejectsWhenNoActiveSource() throws InterruptedException {
        final CommandReply reply = roundTrip(sourceId -> Optional.empty(), "src.gone");
        assertEquals("SOURCE_UNAVAILABLE", assertInstanceOf(CommandReply.Reject.class, reply).code());
    }

    @Test
    void rejectsWhenSourceDoesNotSupportCommands() throws InterruptedException {
        final DataSourcePlugin plugin = new FakePlugin(Set.of(Capability.SUBSCRIBE), (request, callback) -> { });
        final CommandReply reply = roundTrip(sourceId -> Optional.of(plugin), "src.sub");
        assertEquals("UNSUPPORTED", assertInstanceOf(CommandReply.Reject.class, reply).code());
    }

    @Test
    void anActionPluginNeedsNoCommandCapability() throws InterruptedException {
        // The conflation ADR-0029 §8 removes: an action servicer had to declare itself a
        // command-capable DATA SOURCE. Implementing the interface IS the declaration now, so this
        // plugin has NO capabilities at all and is still eligible.
        final FakeActionPlugin plugin = new FakeActionPlugin((request, callback) -> {
            callback.ack();
            callback.result(FieldMap.builder().string("echo", request.commandId()).build());
        });

        final CommandReply reply = roundTrip(sourceId -> Optional.of(plugin), "src.act");

        assertEquals("sim.ping",
                assertInstanceOf(CommandReply.Result.class, reply).payload().getString("echo"));
    }

    @Test
    void aDataSourceWithoutTheCapabilityIsStillRejectedEvenThoughEveryPluginHasExecute() throws InterruptedException {
        // `execute` moved onto `Plugin`, so every configured instance now HAS the method. If having it
        // were the same as being allowed to serve it, this dispatch would reach the default and throw
        // — which the bridge would report as INTERNAL, i.e. a plugin fault for what is a config one.
        final DataSourcePlugin plugin = new FakePlugin(Set.of(Capability.SUBSCRIBE), (request, callback) -> {
            throw new AssertionError("an ineligible plugin must not be dispatched to");
        });

        final CommandReply reply = roundTrip(sourceId -> Optional.of(plugin), "src.sub");

        assertEquals("UNSUPPORTED", assertInstanceOf(CommandReply.Reject.class, reply).code());
    }

    @Test
    void rejectsInternalWhenThePluginThrows() throws InterruptedException {
        final DataSourcePlugin plugin = new FakePlugin(Set.of(Capability.COMMAND), (request, callback) -> {
            throw new IllegalStateException("boom");
        });
        final CommandReply reply = roundTrip(sourceId -> Optional.of(plugin), "src.bad");
        assertEquals("INTERNAL", assertInstanceOf(CommandReply.Reject.class, reply).code());
    }

    @Test
    void rejectsInternalOnAMalformedReply() throws InterruptedException {
        // a plugin that produces an invalid reply (null payload) must still yield a single typed reject
        final DataSourcePlugin plugin = new FakePlugin(Set.of(Capability.COMMAND),
                (request, callback) -> callback.result(null));
        final CommandReply reply = roundTrip(sourceId -> Optional.of(plugin), "src.x");
        assertEquals("INTERNAL", assertInstanceOf(CommandReply.Reject.class, reply).code());
    }

    @Test
    void propagatesAPluginReject() throws InterruptedException {
        final DataSourcePlugin plugin = new FakePlugin(Set.of(Capability.COMMAND), (request, callback) ->
                callback.reject("BUSINESS", "denied", List.of()));
        final CommandReply reply = roundTrip(sourceId -> Optional.of(plugin), "src.x");
        assertEquals("BUSINESS", assertInstanceOf(CommandReply.Reject.class, reply).code());
    }

    /** Services actions only: no data-source half, no capabilities, and eligible for commands. */
    private static final class FakeActionPlugin implements ActionPlugin {
        private final BiConsumer<CommandRequest, CommandCallback> behavior;

        private FakeActionPlugin(final BiConsumer<CommandRequest, CommandCallback> commandBehavior) {
            this.behavior = commandBehavior;
        }

        @Override
        public PluginDescriptor descriptor() {
            return PluginDescriptor.forActions("fake.action", Version.of(0, 1, 0), Version.of(0, 1, 0));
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

    private static final class FakePlugin implements DataSourcePlugin {
        private final Set<Capability> capabilities;
        private final BiConsumer<CommandRequest, CommandCallback> behavior;

        private FakePlugin(final Set<Capability> caps,
                final BiConsumer<CommandRequest, CommandCallback> commandBehavior) {
            this.capabilities = caps;
            this.behavior = commandBehavior;
        }

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor("fake", Version.of(0, 1, 0), Version.of(0, 1, 0), capabilities);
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
