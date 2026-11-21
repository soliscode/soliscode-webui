/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.command.CommandContext;
import com.soliscode.webui.command.CommandEvent;
import com.soliscode.webui.command.CommandFrame;
import com.soliscode.webui.command.CommandOutbound;
import com.soliscode.webui.command.LoggingCommandAudit;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.simulator.MarketSimulatorPlugin;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.plugin.host.CommandBridge;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.transport.inproc.InProcTransport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end command pipeline through the real wired components: {@link CommandService} (router) over an
 * {@link InProcTransport} to the {@link CommandBridge} and a {@link DefaultPluginHost}-supervised plugin.
 * Proves the full ACK→RESULT path to the simulator, the dual-timeout terminal, validation rejects, and the
 * L4 routing-overhead SLO.
 */
class CommandPipelineIntegrationTest {

    private static final String GROUP = CommandService.ADAPTER_GROUP;

    private static AppDefinition app(final String commands) {
        final String json = """
            { "metadataVersion": "1.0", "app": { "id": "it", "version": "1.0.0" },
              "dataSources": [{ "id": "orders", "plugin": "soliscode.market-simulator", "adapterGroup": "%s" }],
              "commands": %s }""".formatted(GROUP, commands);
        return new AppDefinition("it", "1.0.0", "etag", json);
    }

    private static CommandContext context(final CommandOutbound outbound) {
        return new CommandContext("sess-1", "", "user-1", "it", Set.of(), Map.of(), outbound);
    }

    private static void awaitActive(final DefaultPluginHost host, final String sourceId) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (host.activePlugin(sourceId).isEmpty() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    @Test
    void commandFlowsThroughTheBridgeToTheSimulatorAndResults() throws Exception {
        final PluginDescriptor descriptor = new MarketSimulatorPlugin().descriptor();
        final CommandCatalog catalog = CommandCatalog.compile(app(
                "[{ \"id\": \"cmd.ping\", \"source\": \"orders\", \"timeoutMs\": 2000, "
                + "\"unknownOutcomeGuidance\": \"x\", \"params\": [{ \"id\": \"note\", \"type\": \"string\" }] }]"));
        try (InProcTransport transport = new InProcTransport();
                DefaultPluginHost host = DefaultPluginHost.create(transport,
                        PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, MarketSimulatorPlugin.class))));
                CommandService service =
                        CommandService.forHost(transport, host, catalog, new LoggingCommandAudit())) {
            host.startSource(new SourceDefinition("orders", descriptor.pluginId(),
                    Map.of("instrumentCount", "5"), List.of(TableSpec.of("prices", List.of("symbol")))));
            awaitActive(host, "orders");

            final List<CommandEvent> events = new CopyOnWriteArrayList<>();
            final CountDownLatch terminal = new CountDownLatch(1);
            service.submit(context(recording(events, terminal)),
                    CommandFrame.ungrouped(1, 1L, "cmd.ping", FieldMap.builder().string("note", "hi").build()));

            assertTrue(terminal.await(5, TimeUnit.SECONDS), "a terminal event should arrive");
            assertInstanceOf(CommandEvent.Ack.class, events.get(0), "ACK first");
            final CommandEvent.Result result = assertInstanceOf(CommandEvent.Result.class, events.get(1));
            assertEquals("ok", result.payload().getString("status"));
            assertEquals("cmd.ping", result.payload().getString("commandId"));
        }
    }

    @Test
    void aNonReplyingPluginTimesOut() throws Exception {
        final CommandCatalog catalog = CommandCatalog.compile(app(
                "[{ \"id\": \"cmd.slow\", \"source\": \"orders\", \"timeoutMs\": 150, "
                + "\"unknownOutcomeGuidance\": \"x\", \"params\": [] }]"));
        final DataSourcePlugin silent = new SilentPlugin();
        try (InProcTransport transport = new InProcTransport();
                CommandService service = new CommandService(
                        transport, sourceId -> Optional.of(silent), catalog, new LoggingCommandAudit(),
                        (sourceId, tableId) -> { })) {
            final List<CommandEvent> events = new CopyOnWriteArrayList<>();
            final CountDownLatch terminal = new CountDownLatch(1);
            service.submit(context(recording(events, terminal)),
                    CommandFrame.ungrouped(1, 1L, "cmd.slow", FieldMap.empty()));

            assertTrue(terminal.await(5, TimeUnit.SECONDS), "a terminal event should arrive");
            assertInstanceOf(CommandEvent.Ack.class, events.get(0));
            assertInstanceOf(CommandEvent.Timeout.class, events.get(1));
        }
    }

    @Test
    void invalidParametersAreRejectedWithoutAck() throws Exception {
        final CommandCatalog catalog = CommandCatalog.compile(app(
                "[{ \"id\": \"cmd.req\", \"source\": \"orders\", \"timeoutMs\": 2000, "
                + "\"unknownOutcomeGuidance\": \"x\", "
                + "\"params\": [{ \"id\": \"amount\", \"type\": \"int64\", \"required\": true, \"minimum\": 1 }] }]"));
        try (InProcTransport transport = new InProcTransport();
                CommandService service = new CommandService(transport, sourceId -> Optional.of(new SilentPlugin()),
                        catalog, new LoggingCommandAudit(), (sourceId, tableId) -> { })) {
            final List<CommandEvent> events = new CopyOnWriteArrayList<>();
            final CountDownLatch terminal = new CountDownLatch(1);
            service.submit(context(recording(events, terminal)),
                    CommandFrame.ungrouped(1, 1L, "cmd.req", FieldMap.empty()));   // missing required 'amount'

            assertTrue(terminal.await(5, TimeUnit.SECONDS));
            final CommandEvent.Reject reject = assertInstanceOf(CommandEvent.Reject.class, events.get(0));
            assertEquals("VALIDATION", reject.code());
            assertEquals(1, events.size(), "a validation reject carries no ACK");
        }
    }

    @Test
    void activateSwapsTheCatalog() throws Exception {
        final CommandCatalog withCommand = CommandCatalog.compile(app(
                "[{ \"id\": \"cmd.ping\", \"source\": \"orders\", \"timeoutMs\": 150, "
                + "\"unknownOutcomeGuidance\": \"x\", \"params\": [] }]"));
        try (InProcTransport transport = new InProcTransport();
                CommandService service = new CommandService(transport, sourceId -> Optional.of(new SilentPlugin()),
                        CommandCatalog.EMPTY, new LoggingCommandAudit(), (sourceId, tableId) -> { })) {
            final List<CommandEvent> before = new CopyOnWriteArrayList<>();
            final CountDownLatch beforeTerminal = new CountDownLatch(1);
            service.submit(context(recording(before, beforeTerminal)),
                    CommandFrame.ungrouped(1, 1L, "cmd.ping", FieldMap.empty()));
            assertTrue(beforeTerminal.await(5, TimeUnit.SECONDS));
            assertEquals("UNKNOWN_COMMAND", assertInstanceOf(CommandEvent.Reject.class, before.get(0)).code());

            service.activate(withCommand);   // metadata hot-swap makes the command routable
            final CountDownLatch acked = new CountDownLatch(1);
            service.submit(context(event -> {
                if (event instanceof CommandEvent.Ack) {
                    acked.countDown();
                }
            }), CommandFrame.ungrouped(1, 2L, "cmd.ping", FieldMap.empty()));
            assertTrue(acked.await(5, TimeUnit.SECONDS), "after activate the command is routable");
        }
    }

    @Test
    void routingOverheadMeetsTheL4Slo() throws Exception {
        final int warmup = 25;
        final int submissions = 200;
        final PluginDescriptor descriptor = new MarketSimulatorPlugin().descriptor();
        final CommandCatalog catalog = CommandCatalog.compile(app(
                "[{ \"id\": \"cmd.ping\", \"source\": \"orders\", \"timeoutMs\": 2000, "
                + "\"unknownOutcomeGuidance\": \"x\", \"params\": [] }]"));
        try (InProcTransport transport = new InProcTransport();
                DefaultPluginHost host = DefaultPluginHost.create(transport,
                        PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, MarketSimulatorPlugin.class))));
                CommandService service =
                        CommandService.forHost(transport, host, catalog, new LoggingCommandAudit())) {
            host.startSource(new SourceDefinition("orders", descriptor.pluginId(),
                    Map.of("instrumentCount", "5"), List.of(TableSpec.of("prices", List.of("symbol")))));
            awaitActive(host, "orders");

            // Warm the JIT + virtual-thread pool so the cold start doesn't skew the tail (negative
            // correlations keep these off the measured key space).
            for (int i = 0; i < warmup; i++) {
                awaitAck(service, -1 - i);
            }

            // Per-command routing overhead = submit→ACK, measured one at a time so the figure is the router's
            // added latency, not virtual-thread scheduling contention from an artificial burst. This is a
            // per-command overhead check, not a load test (full load profiling lives in the perf suite).
            final List<Long> ackLatencyMicros = new ArrayList<>();
            for (int i = 0; i < submissions; i++) {
                final long startNanos = System.nanoTime();
                final long[] ackNanos = {0L};
                final CountDownLatch acked = new CountDownLatch(1);
                final CommandOutbound outbound = event -> {
                    if (event instanceof CommandEvent.Ack) {
                        ackNanos[0] = System.nanoTime();
                        acked.countDown();
                    }
                };
                service.submit(context(outbound), CommandFrame.ungrouped(1, i, "cmd.ping", FieldMap.empty()));
                assertTrue(acked.await(5, TimeUnit.SECONDS), "command " + i + " should be acknowledged");
                ackLatencyMicros.add((ackNanos[0] - startNanos) / 1_000);
            }

            ackLatencyMicros.sort(null);
            final long p99 = ackLatencyMicros.get((int) Math.ceil(submissions * 0.99) - 1);
            assertTrue(p99 < Duration.ofMillis(25).toNanos() / 1_000,
                    "L4 routing overhead p99 should be < 25ms, was " + p99 + "us");
        }
    }

    private static void awaitAck(final CommandService service, final long correlation) throws InterruptedException {
        final CountDownLatch acked = new CountDownLatch(1);
        service.submit(context(event -> {
            if (event instanceof CommandEvent.Ack) {
                acked.countDown();
            }
        }), CommandFrame.ungrouped(1, correlation, "cmd.ping", FieldMap.empty()));
        assertTrue(acked.await(5, TimeUnit.SECONDS), "warm-up command " + correlation + " should be acknowledged");
    }

    private static CommandOutbound recording(final List<CommandEvent> events, final CountDownLatch terminal) {
        return event -> {
            events.add(event);
            if (event instanceof CommandEvent.Result || event instanceof CommandEvent.Reject
                    || event instanceof CommandEvent.Timeout) {
                terminal.countDown();
            }
        };
    }

    /** A COMMAND-capable plugin that never replies — drives the router's deadline. */
    private static final class SilentPlugin implements DataSourcePlugin {
        private final AtomicLong ignored = new AtomicLong();

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor("silent", Version.of(0, 1, 0), Version.of(0, 1, 0),
                    Set.of(Capability.COMMAND));
        }

        @Override
        public void init(final PluginContext pluginContext) {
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
            ignored.incrementAndGet();   // accept but never reply — the deadline produces TIMEOUT
        }
    }
}
