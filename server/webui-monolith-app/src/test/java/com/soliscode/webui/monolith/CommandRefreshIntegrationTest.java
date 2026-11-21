/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.command.CommandContext;
import com.soliscode.webui.command.CommandEvent;
import com.soliscode.webui.command.CommandFrame;
import com.soliscode.webui.command.LoggingCommandAudit;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #316's acceptance case, end to end in the monolith's wiring: a command served by an ACTION plugin
 * makes a table served by a different, DATA-SOURCE plugin re-read at once, because the command's metadata
 * names it in {@code refreshes} (doc 07 §A command's {@code refreshes}).
 *
 * <p>The table has no {@code refreshMs}, so after its opening read the only thing that can read it again
 * is the command. The two plugins share nothing but the run counter that stands in for the system they
 * both front, which is the point: neither knows the other exists.
 */
@Timeout(60)
final class CommandRefreshIntegrationTest {

    private static final String GROUP = CommandService.ADAPTER_GROUP;
    private static final TableScope RUNS = new TableScope("runs", FieldMap.empty());
    private static final long AWAIT_NANOS = 10_000_000_000L;

    /** The "system" both plugins front: the action plugin starts runs, the data source lists them. */
    private static final AtomicInteger RUNS_STARTED = new AtomicInteger();
    /** Reads of the runs table, and the run count the last one saw. */
    private static final AtomicInteger READS = new AtomicInteger();
    private static final AtomicInteger LAST_SEEN = new AtomicInteger(-1);
    /** A parked {@code cmd.held-start}, answered when the test says so. */
    private static final AtomicReference<CommandCallback> PARKED = new AtomicReference<>();

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;
    private CommandService service;
    private DemandPublisher demand;

    @AfterEach
    void tearDown() {
        if (demand != null) {
            demand.close();
        }
        if (service != null) {
            service.close();
        }
        if (host != null) {
            host.close();
        }
        transport.close();
        RUNS_STARTED.set(0);
        READS.set(0);
        LAST_SEEN.set(-1);
        PARKED.set(null);
    }

    private static AppDefinition app() {
        return app("[\"runs\"]", "");
    }

    /** {@code startRunRefreshes}: cmd.start-run's refreshes; {@code moreTables}: extra table entries. */
    private static AppDefinition app(final String startRunRefreshes, final String moreTables) {
        final String json = """
            { "metadataVersion": "1.29", "app": { "id": "it", "version": "1.0.0" },
              "dataSources": [
                { "id": "src.admin", "plugin": "test.admin", "adapterGroup": "%1$s" },
                { "id": "src.sim", "plugin": "test.runs", "adapterGroup": "%1$s" } ],
              "tables": [
                { "id": "runs", "type": "source", "source": "src.sim", "key": ["id"],
                  "columns": [{ "id": "id", "type": "string" }, { "id": "count", "type": "int64" }],
                  "mode": "snapshot" }%2$s ],
              "commands": [
                { "id": "cmd.start-run", "title": "Start", "source": "src.admin", "timeoutMs": 2000,
                  "unknownOutcomeGuidance": "Check the runs table.", "params": [], "refreshes": %3$s },
                { "id": "cmd.note", "title": "Note", "source": "src.admin", "timeoutMs": 2000,
                  "unknownOutcomeGuidance": "Nothing to check.", "params": [] },
                { "id": "cmd.refuse", "title": "Refuse", "source": "src.admin", "timeoutMs": 2000,
                  "unknownOutcomeGuidance": "Nothing to check.", "params": [], "refreshes": ["runs"] },
                { "id": "cmd.held-start", "title": "Start later", "source": "src.admin", "timeoutMs": 5000,
                  "unknownOutcomeGuidance": "Check the runs table.", "params": [], "refreshes": ["runs"] } ] }"""
                .formatted(GROUP, moreTables, startRunRefreshes);
        return new AppDefinition("it", "1.0.0", "etag", json);
    }

    private void start() {
        host = DefaultPluginHost.create(transport, PluginRegistry.of(List.of(
                new DiscoveredPlugin(new AdminActions().descriptor(), AdminActions.class),
                new DiscoveredPlugin(new RunsSource().descriptor(), RunsSource.class))));
        host.setInvalidationFloor(Duration.ZERO);
        // The backend's own wiring (MarketDataBackend boots with forHost), not a hand-built copy of it.
        service = CommandService.forHost(transport, host, CommandCatalog.compile(app()), new LoggingCommandAudit());
        host.startSource(new SourceDefinition("src.admin", "test.admin", Map.of(), List.of()));
        host.startSource(new SourceDefinition("src.sim", "test.runs", Map.of(), List.of(new TableSpec("runs",
                List.of("id"), TableSpec.of("runs", List.of("id")).schema(), Map.of(), List.of(),
                TableSpec.Feed.polled(Duration.ZERO)))));
        awaitTrue(() -> host.activePlugin("src.admin").isPresent(), "the action plugin started");
        demand = transport.demandPublisher("ui-1");
        demand.demandScopes(Set.of(RUNS));
        awaitTrue(() -> READS.get() >= 1, "the runs table opened");
    }

    private CommandEvent submit(final String commandId) throws InterruptedException {
        final List<CommandEvent> events = new CopyOnWriteArrayList<>();
        final CountDownLatch terminal = send(commandId, events);
        assertTrue(terminal.await(5, TimeUnit.SECONDS), "a terminal event should arrive");
        return events.get(events.size() - 1);
    }

    private CountDownLatch send(final String commandId, final List<CommandEvent> events) {
        final CountDownLatch terminal = new CountDownLatch(1);
        service.submit(new CommandContext("sess-1", "", "user-1", "it", Set.of(), Map.of(), event -> {
            events.add(event);
            if (!(event instanceof CommandEvent.Ack)) {
                terminal.countDown();
            }
        }), CommandFrame.ungrouped(1, 1L, commandId, FieldMap.empty()));
        return terminal;
    }

    private static void awaitTrue(final java.util.function.BooleanSupplier condition, final String what) {
        final long deadline = System.nanoTime() + AWAIT_NANOS;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, what);
            Thread.onSpinWait();
        }
    }

    private static void settleFor(final long millis) {
        final long until = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    @Test
    void anActionPluginsCommandReReadsADataSourcePluginsTableAtOnce() throws Exception {
        start();
        final int opened = READS.get();
        assertEquals(0, LAST_SEEN.get(), "the opening read saw no runs");

        assertInstanceOf(CommandEvent.Result.class, submit("cmd.start-run"));

        awaitTrue(() -> READS.get() > opened, "the command re-read the table, with no cadence to do it");
        awaitTrue(() -> LAST_SEEN.get() == 1, "and the re-read saw the run the command started");
        // Awaited, not asserted: the host counts AFTER dispatching the read, so the read can finish first.
        awaitTrue(() -> host.commandRefreshesAccepted() == 1, "the refresh was counted");
    }

    @Test
    void aCommandThatNamesNoTableReReadsNothing() throws Exception {
        start();
        final int opened = READS.get();

        assertInstanceOf(CommandEvent.Result.class, submit("cmd.note"));

        settleFor(400);
        assertEquals(opened, READS.get(), "no refreshes, no read");
        assertEquals(0, host.commandRefreshesAccepted());
    }

    @Test
    void aRejectedCommandReReadsNothingEvenWhenItNamesTheTable() throws Exception {
        start();
        final int opened = READS.get();

        assertInstanceOf(CommandEvent.Reject.class, submit("cmd.refuse"));

        settleFor(400);
        assertEquals(opened, READS.get(), "only a result refreshes");
        assertEquals(0, host.commandRefreshesAccepted());
    }

    /**
     * The refresh plan is the SUBMITTED command's (command-router.md §Refresh on success, "Bound at
     * submit"). The plugin holds the result while an activation removes the command from the catalog; a
     * lookup at result time would find nothing, and this table, with no cadence, would never show the run.
     */
    @Test
    void aResultHeldAcrossAnActivationThatRemovesTheCommandStillRefreshes() throws Exception {
        start();
        final int opened = READS.get();
        final List<CommandEvent> events = new CopyOnWriteArrayList<>();
        final CountDownLatch terminal = send("cmd.held-start", events);
        awaitTrue(() -> PARKED.get() != null, "the plugin parked the command");

        service.activate(CommandCatalog.EMPTY);
        RUNS_STARTED.incrementAndGet();
        PARKED.get().result(FieldMap.builder().string("status", "started").build());

        assertTrue(terminal.await(5, TimeUnit.SECONDS), "the in-flight command still completes");
        awaitTrue(() -> READS.get() > opened, "the submitted command's refresh survived the activation");
        awaitTrue(() -> LAST_SEEN.get() == 1, "and saw the run");
    }

    /** One table whose refresh throws does not cost the next table its refresh (CommandService.refreshFor). */
    @Test
    void aRefreshThatThrowsDoesNotSkipTheNextTable() throws Exception {
        final List<String> refreshed = new CopyOnWriteArrayList<>();
        service = new CommandService(transport, sourceId -> java.util.Optional.of(new AdminActions()),
                CommandCatalog.compile(app("[\"runs\", \"agents\"]", ", { \"id\": \"agents\", \"type\": \"source\","
                        + " \"source\": \"src.sim\", \"key\": [\"id\"], \"columns\": [{ \"id\": \"id\","
                        + " \"type\": \"string\" }], \"mode\": \"snapshot\" }")), new LoggingCommandAudit(),
                (sourceId, tableId) -> {
                    refreshed.add(tableId);
                    if ("runs".equals(tableId)) {
                        throw new IllegalStateException("first table");
                    }
                });

        assertInstanceOf(CommandEvent.Result.class, submit("cmd.start-run"));

        awaitTrue(() -> refreshed.size() == 2, "both tables were asked");
        assertEquals(List.of("runs", "agents"), refreshed);
    }

    /** The action half: starts a run, or refuses. Serves no table. */
    public static final class AdminActions implements ActionPlugin {

        @Override
        public PluginDescriptor descriptor() {
            return PluginDescriptor.forActions("test.admin", Version.of(0, 1, 0), Version.of(0, 5, 0));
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
            switch (request.commandId()) {
                case "cmd.start-run" -> {
                    RUNS_STARTED.incrementAndGet();      // the effect, visible BEFORE the result (#316)
                    callback.result(FieldMap.builder().string("status", "started").build());
                }
                case "cmd.refuse" -> callback.reject("BUSINESS", "not now", List.of());
                case "cmd.held-start" -> PARKED.set(callback);   // answered by the test
                default -> callback.result(FieldMap.empty());
            }
        }
    }

    /** The data-source half: a pull table listing the runs. Has no command capability. */
    public static final class RunsSource implements DataSourcePlugin {

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor("test.runs", Version.of(0, 1, 0), Version.of(0, 5, 0),
                    Set.of(Capability.SNAPSHOT));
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
        public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
            final int seen = RUNS_STARTED.get();
            LAST_SEEN.set(seen);
            READS.incrementAndGet();
            final Iterator<Map.Entry<RecordKey, FieldMap>> rows = List.of(Map.entry(RecordKey.of("all"),
                    FieldMap.builder().put("id", "all").put("count", (long) seen).build())).iterator();
            return new SnapshotResult() {
                @Override
                public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                    return rows;
                }

                @Override
                public boolean truncated() {
                    return false;
                }

                @Override
                public void close() {
                }
            };
        }
    }
}
