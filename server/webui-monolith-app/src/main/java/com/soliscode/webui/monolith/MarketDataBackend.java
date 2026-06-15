package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.simulator.MarketSimulatorPlugin;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.protocol.v1.ColumnSchema;
import com.soliscode.webui.protocol.v1.ColumnType;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.view.MaterializedTable;

/**
 * The monolith's M1 data path wired end to end (ADR-0002, implementation-plan item 7): the market
 * simulator publishes record deltas onto the in-process transport, and a UI-server-side handler
 * materializes them into a keyed {@link MaterializedTable} that subscriptions view. One shared
 * source table ({@code prices}); the Metadata Service (M4) replaces the hardcoded table + schema.
 */
@Component
public final class MarketDataBackend {

    /** The single demo source table id for M1. */
    public static final String TABLE_REF = "prices";

    private static final Logger log = LoggerFactory.getLogger(MarketDataBackend.class);

    private static final List<ColumnSchema> SCHEMA = List.of(
            column("symbol", ColumnType.COLUMN_TYPE_STRING),
            column("price", ColumnType.COLUMN_TYPE_DECIMAL),
            column("bidSize", ColumnType.COLUMN_TYPE_INT64),
            column("askSize", ColumnType.COLUMN_TYPE_INT64),
            column("lastUpdate", ColumnType.COLUMN_TYPE_TIMESTAMP));

    /** Container-instantiated endpoints (not Spring beans) reach the shared backend through this. */
    private static volatile MarketDataBackend instance;

    private final MaterializedTable table = new MaterializedTable(TABLE_REF);

    private InProcTransport transport;
    private VirtualThreadScheduler pluginScheduler;
    private MarketSimulatorPlugin simulator;
    private RecordSubscription recordSubscription;
    private Subscription simulatorSubscription;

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

        // Adapter side: run the simulator and bridge its emissions onto the bus.
        pluginScheduler = new VirtualThreadScheduler();
        // 10k instruments at ~5k updates/sec (50 ticks × 100) — the grid v1 load target (doc 14).
        final PluginContext ctx = new SimplePluginContext(TABLE_REF + "-sim",
                Map.of("instrumentCount", "10000", "ticksPerSecond", "50", "updatesPerTick", "100"),
                pluginScheduler);
        simulator = new MarketSimulatorPlugin();
        simulator.init(ctx);
        simulator.start();

        final RecordPublisher publisher = transport.recordPublisher(TABLE_REF);
        simulatorSubscription = simulator.subscribe(
                TableSpec.of(TABLE_REF, List.of("symbol")), new BusBridge(publisher));
        instance = this;
        log.info("market data backend started: table={}", TABLE_REF);
    }

    /** The running backend, or null before startup (used by container-instantiated endpoints). */
    public static MarketDataBackend instance() {
        return instance;
    }

    @PreDestroy
    public void stop() {
        instance = null;
        closeQuietly(simulatorSubscription);
        if (simulator != null) {
            simulator.stop();
        }
        if (pluginScheduler != null) {
            pluginScheduler.close();
        }
        closeQuietly(recordSubscription);
        if (transport != null) {
            transport.close();
        }
    }

    public MaterializedTable table() {
        return table;
    }

    public List<ColumnSchema> schema() {
        return SCHEMA;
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

    /** Bridges plugin {@link SubscriptionListener} callbacks onto the transport as record deltas. */
    private static final class BusBridge implements SubscriptionListener {

        private final RecordPublisher publisher;

        private BusBridge(final RecordPublisher busPublisher) {
            this.publisher = busPublisher;
        }

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            publisher.publish(new RecordDelta.Upsert(key, fields), nowMicros());
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            publisher.publish(new RecordDelta.Patch(key, changed), nowMicros());
        }

        @Override
        public void onDelete(final RecordKey key) {
            publisher.publish(new RecordDelta.Delete(key), nowMicros());
        }

        @Override
        public void onClear() {
            publisher.publish(new RecordDelta.Clear(), nowMicros());
        }

        private static long nowMicros() {
            return System.currentTimeMillis() * 1_000L;
        }
    }
}
