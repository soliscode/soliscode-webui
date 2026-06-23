package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.simulator.MarketSimulatorPlugin;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.protocol.v1.ColumnSchema;
import com.soliscode.webui.protocol.v1.ColumnType;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.view.MaterializedTable;

/**
 * The monolith's data path wired end to end through the {@link DefaultPluginHost plugin host} — the
 * same adapter-side code path the two-tier deployment uses (ADR-0002; plugin-host.md). The host runs
 * the market simulator as a supervised source: it instantiates and supervises the plugin, opens its
 * subscription on bus demand, normalizes emissions onto the in-process transport, and serves snapshots.
 * The UI-server side declares demand for the table and drains the bus into a keyed
 * {@link MaterializedTable} that subscriptions view. One shared source table ({@code prices}); the
 * Metadata Service (M4) replaces the hardcoded table + schema, and a discovered jar replaces the
 * classpath-bundled simulator.
 */
@Component
public final class MarketDataBackend {

    /** The single demo source table id for M1. */
    public static final String TABLE_REF = "prices";

    /**
     * A small, static, deterministic self-referencing tree table (M6.21 hierarchy). It is NOT fed by
     * the simulator — its rows are fixed at startup — so subscription tests can assert flattened order,
     * collapsed totals, and expand without churn. The dev-harness metadata + Playwright e2e build on it.
     */
    public static final String TREE_TABLE_REF = "tree";
    /** The {@code tree} table's parent-reference column (a self-reference into the row-key space). */
    public static final String TREE_PARENT_COLUMN = "parent";

    private static final String SOURCE_ID = TABLE_REF + "-sim";
    private static final String UI_SERVER_ID = "monolith-ui";

    private static final Logger log = LoggerFactory.getLogger(MarketDataBackend.class);

    private static final List<ColumnSchema> SCHEMA = List.of(
            column("symbol", ColumnType.COLUMN_TYPE_STRING),
            column("price", ColumnType.COLUMN_TYPE_DECIMAL),
            column("bidSize", ColumnType.COLUMN_TYPE_INT64),
            column("askSize", ColumnType.COLUMN_TYPE_INT64),
            column("lastUpdate", ColumnType.COLUMN_TYPE_TIMESTAMP));

    /** The {@code tree} table's real columns ({@code parent} is the self-reference; not synthetic). */
    private static final List<ColumnSchema> TREE_SCHEMA = List.of(
            column("id", ColumnType.COLUMN_TYPE_STRING),
            column(TREE_PARENT_COLUMN, ColumnType.COLUMN_TYPE_STRING),
            column("label", ColumnType.COLUMN_TYPE_STRING));

    /** Container-instantiated endpoints (not Spring beans) reach the shared backend through this. */
    private static volatile MarketDataBackend instance;

    private final MaterializedTable table = new MaterializedTable(TABLE_REF);
    private final MaterializedTable treeTable = new MaterializedTable(TREE_TABLE_REF);
    // Subscribable tables by ref → the table + the schema announced in SUBSCRIBED.
    private final Map<String, TableHandle> tables = new ConcurrentHashMap<>();
    private final NotificationGateway notifications;

    private InProcTransport transport;
    private DefaultPluginHost host;
    private CommandService commandService;
    private DemandPublisher demandPublisher;
    private RecordSubscription recordSubscription;
    private final CommandAudit commandAudit;

    public MarketDataBackend(final NotificationGateway notificationGateway, final CommandAudit audit) {
        this.notifications = notificationGateway;
        this.commandAudit = audit;
    }

    @PostConstruct
    public void start() {
        transport = new InProcTransport();
        // UI-server side: drain the bus into the materialized table.
        recordSubscription = transport.subscribeRecords(TABLE_REF, new RecordHandler() {
            @Override
            public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                    final RecordDelta delta) {
                table.apply(delta);
            }

            @Override
            public void onClear() {
                table.apply(new RecordDelta.Clear());
            }

            @Override
            public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
                log.warn("bus gap on {} partition {}: expected {} got {}", TABLE_REF, partition,
                        expectedSeq, gotSeq);
            }

            @Override
            public void onStatus(final TableStatus status) {
                log.info("source status for {}: {}", TABLE_REF, status.state());
            }
        });

        // UI-server side: declare demand for the table before starting the source, so the host opens the
        // simulator subscription at start (catch-up) rather than waiting a demand-poll cycle.
        demandPublisher = transport.demandPublisher(UI_SERVER_ID);
        demandPublisher.demand(Set.of(TABLE_REF));

        // Adapter side: run the simulator under the plugin host (supervision + demand-driven ingest +
        // snapshot serving). The simulator is bundled on the classpath, so the host runs over a preloaded
        // registry rather than discovering jars.
        final PluginDescriptor descriptor = new MarketSimulatorPlugin().descriptor();
        host = DefaultPluginHost.create(transport, PluginRegistry.of(
                List.of(new DiscoveredPlugin(descriptor, MarketSimulatorPlugin.class))));
        // Plugin intake: plugin-raised notifications (rate-capped by the host) fan out to entitled sessions.
        host.setNotificationSink(notifications::raiseFromSource);
        // 10k instruments at ~5k updates/sec (50 ticks × 100) — the grid v1 load target (doc 14).
        host.startSource(new SourceDefinition(SOURCE_ID, descriptor.pluginId(),
                Map.of("instrumentCount", "10000", "ticksPerSecond", "50", "updatesPerTick", "100"),
                List.of(TableSpec.of(TABLE_REF, List.of("symbol")))));

        // Command path: the router (UI-server side) + the plugin-host command bridge (adapter side) over the
        // same in-proc bus. The catalog is compiled from the active metadata (the bundled dev-harness defines
        // no commands yet, so it is empty today); re-activation on metadata hot-swap + the SWP COMMAND-frame
        // receive binding are the tracked follow-up.
        commandService = new CommandService(transport, host::activePlugin, commandCatalog(), commandAudit);

        // Register the subscribable tables. The simulator-fed prices table and the static tree fixture.
        tables.put(TABLE_REF, new TableHandle(table, SCHEMA));
        tables.put(TREE_TABLE_REF, new TableHandle(treeTable, TREE_SCHEMA));
        seedTree();

        instance = this;
        log.info("market data backend started via plugin host: table={} source={}", TABLE_REF, SOURCE_ID);
    }

    /**
     * Seeds the static demo tree (M6.21): two roots, a subtree under {@code a} two levels deep. Sorting
     * by {@code id} keeps siblings deterministic. The {@code parent} column references the row key space.
     * <pre>
     *   a (Alpha)            depth 0
     *   ├─ a-1 (Alpha-1)     depth 1, hasChildren
     *   │  └─ a-1-x          depth 2
     *   └─ a-2 (Alpha-2)     depth 1, leaf
     *   b (Bravo)            depth 0, leaf
     * </pre>
     */
    private void seedTree() {
        treeTable.apply(treeNode("a", "", "Alpha"));
        treeTable.apply(treeNode("b", "", "Bravo"));
        treeTable.apply(treeNode("a-1", "a", "Alpha-1"));
        treeTable.apply(treeNode("a-2", "a", "Alpha-2"));
        treeTable.apply(treeNode("a-1-x", "a-1", "Alpha-1-X"));
    }

    private static RecordDelta treeNode(final String id, final String parent, final String label) {
        return new RecordDelta.Upsert(RecordKey.of(id), FieldMap.builder()
                .string("id", id)
                .string(TREE_PARENT_COLUMN, parent)
                .string("label", label)
                .build());
    }

    /** The monolith's command service (router + adapter bridge), or null before startup. */
    public CommandService commandService() {
        return commandService;
    }

    /** Compile the command catalog from the active (profile-selected) metadata, or empty if none yet. */
    private static CommandCatalog commandCatalog() {
        final MetadataService metadata = MetadataService.instance();
        if (metadata == null) {
            return CommandCatalog.EMPTY;
        }
        return metadata.active(metadata.activeAppId()).map(CommandCatalog::compile).orElse(CommandCatalog.EMPTY);
    }

    /** The running backend, or null before startup (used by container-instantiated endpoints). */
    public static MarketDataBackend instance() {
        return instance;
    }

    @PreDestroy
    public void stop() {
        instance = null;
        if (commandService != null) {
            commandService.close();
        }
        if (demandPublisher != null) {
            demandPublisher.close();
        }
        if (host != null) {
            host.close();   // stops the source: the simulator and its subscription are torn down
        }
        closeQuietly(recordSubscription);
        if (transport != null) {
            transport.close();
        }
    }

    /** The subscribable table + schema for {@code tableRef}, or empty if no such table exists. */
    public Optional<TableHandle> tableHandle(final String tableRef) {
        return Optional.ofNullable(tables.get(tableRef));
    }

    /** A subscribable table and the column schema announced in its SUBSCRIBED frame. */
    public record TableHandle(MaterializedTable table, List<ColumnSchema> schema) {
    }

    private static void closeQuietly(final AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (final Exception e) {
            log.warn("close failed", e);
        }
    }

    private static ColumnSchema column(final String id, final ColumnType type) {
        return ColumnSchema.newBuilder().setId(id).setType(type).build();
    }
}
