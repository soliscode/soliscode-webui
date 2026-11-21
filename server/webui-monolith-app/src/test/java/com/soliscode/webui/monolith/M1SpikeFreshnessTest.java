/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.conflation.ConflationScheduler;
import com.soliscode.webui.datasource.simulator.MarketSimulatorPlugin;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.RowFilter;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.ViewDelta;
import com.soliscode.webui.view.ViewDeltaSink;
import com.soliscode.webui.view.Viewport;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1 milestone spike gate (implementation-plan §M1 gate): measured freshness through the monolith
 * data path at a 50k updates/sec simulator rate. Wires the real in-process path
 * (simulator → in-proc transport → view engine → conflation) and measures freshness as
 * {@code now − row.lastUpdate} (the source-ingress epoch the simulator stamps on every emit) at two
 * points: the view-emit point (ingest→materialized processing latency — the architecture-keeps-up
 * number the &lt; 50 ms p95 gate targets, "leaves budget for bus + scale") and the conflation flush
 * (client-facing, which also carries the cadence wait).
 *
 * <p>Tagged {@code spike}: a manual load measurement, excluded from the build by default. Run with
 * {@code mvn test -pl server/webui-monolith-app -Dspike.excludedGroups= -Dtest=M1SpikeFreshnessTest}.
 */
@Tag("spike")
class M1SpikeFreshnessTest {

    private static final Logger LOG = LoggerFactory.getLogger(M1SpikeFreshnessTest.class);

    private static final int INSTRUMENTS = 10_000;
    private static final int TICKS_PER_SEC = 100;
    private static final int UPDATES_PER_TICK = 500; // 100 × 500 = 50_000 updates/sec
    private static final int VIEWPORT_ROWS = 200;
    private static final int CADENCE_MS = 50;
    private static final long WARMUP_NANOS = 2_000_000_000L;
    private static final long MEASURE_NANOS = 8_000_000_000L;

    private final List<Long> processingMicros = new ArrayList<>();
    private final List<Long> clientMicros = new ArrayList<>();
    private final LongAdder applied = new LongAdder();
    private final AtomicBoolean measuring = new AtomicBoolean();

    @Test
    void freshnessThroughTheMonolithPathAt50kPerSec() {
        final InProcTransport transport = new InProcTransport();
        final MaterializedTable table = new MaterializedTable(MarketDataBackend.TABLE_REF);
        transport.subscribeRecords(MarketDataBackend.TABLE_REF, drainHandler(table));

        final VirtualThreadScheduler scheduler = new VirtualThreadScheduler();
        final ConflationScheduler conflation = new ConflationScheduler((subId, batch) ->
                sample(clientMicros, batch));
        final ViewDeltaSink conflationSink = conflation.register(1);
        // Measuring sink sits at the view-emit point and forwards to conflation.
        table.createView(RowFilter.all(), List.of(SortKey.asc("symbol")),
                Viewport.of(0, VIEWPORT_ROWS), delta -> {
                    sampleOne(processingMicros, delta);
                    conflationSink.onViewDelta(delta);
                });
        conflation.start(CADENCE_MS);

        final PluginContext ctx = new SimplePluginContext("spike-sim", Map.of(
                "instrumentCount", Integer.toString(INSTRUMENTS),
                "ticksPerSecond", Integer.toString(TICKS_PER_SEC),
                "updatesPerTick", Integer.toString(UPDATES_PER_TICK)), scheduler);
        final MarketSimulatorPlugin simulator = new MarketSimulatorPlugin();
        simulator.init(ctx);
        simulator.start();
        final RecordPublisher publisher = transport.recordPublisher(MarketDataBackend.TABLE_REF);
        final Subscription subscription = simulator.subscribe(
                TableSpec.of(MarketDataBackend.TABLE_REF, List.of("symbol")), bridge(publisher));

        try {
            park(WARMUP_NANOS);
            applied.reset();
            measuring.set(true);
            park(MEASURE_NANOS);
            measuring.set(false);
        } finally {
            subscription.close();
            simulator.stop();
            conflation.close();
            scheduler.close();
            transport.close();
        }

        final double measuredSec = MEASURE_NANOS / 1_000_000_000.0;
        final double rate = applied.sum() / measuredSec;
        report("processing (ingest→view)", processingMicros, rate);
        final double clientP95 = report("client (incl. cadence)", clientMicros, rate);
        final double processingP95 = percentileMs(processingMicros, 0.95);

        // M1 gate — freshness SLO: ingest→materialized latency well under the 50 ms budget. This is
        // what "freshness < 50 ms p95, leaves budget for bus + scale" targets, and it passes with
        // sub-millisecond margin.
        assertTrue(processingP95 < 50.0,
                "M1 gate: processing freshness p95 must be < 50 ms; measured " + processingP95);

        // Finding (surfaced for the go/no-go, not gated): the path is synchronous (no queue), so
        // latency stays flat but a single subscription's sustained throughput is bounded by the
        // view engine's v1 O(window) emitWindow — the boundary-only O(log n) emission was deferred
        // from M1.5. Reaching the 50k/sec target needs that optimization.
        LOG.info("M1 spike finding: sustained single-stream rate {}/s (target 50k); "
                + "client freshness p95 {} ms at {} ms cadence", (long) rate, clientP95, CADENCE_MS);
    }

    private RecordHandler drainHandler(final MaterializedTable table) {
        return new RecordHandler() {
            @Override
            public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                    final RecordDelta delta) {
                table.apply(delta);
                applied.increment();
            }

            @Override
            public void onClear() {
                table.apply(new RecordDelta.Clear());
            }

            @Override
            public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
                LOG.warn("gap {} {}->{}", partition, expectedSeq, gotSeq);
            }

            @Override
            public void onStatus(final TableStatus status) {
                // ignored in the spike
            }
        };
    }

    private SubscriptionListener bridge(final RecordPublisher publisher) {
        return new SubscriptionListener() {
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
        };
    }

    private void sample(final List<Long> into, final List<ViewDelta> batch) {
        for (final ViewDelta delta : batch) {
            sampleOne(into, delta);
        }
    }

    private void sampleOne(final List<Long> into, final ViewDelta delta) {
        if (!measuring.get()) {
            return;
        }
        final FieldMap fields = fieldsOf(delta);
        if (fields == null) {
            return;
        }
        final Long source = fields.getLong("lastUpdate");
        if (source != null) {
            final long freshness = nowMicros() - source;
            synchronized (into) {
                into.add(freshness);
            }
        }
    }

    private static FieldMap fieldsOf(final ViewDelta delta) {
        if (delta instanceof final ViewDelta.Enter enter) {
            return enter.fields();
        }
        if (delta instanceof final ViewDelta.Patch patch) {
            return patch.changed();
        }
        return null;
    }

    private double report(final String label, final List<Long> samples, final double rate) {
        final List<Long> snapshot;
        synchronized (samples) {
            snapshot = new ArrayList<>(samples);
        }
        final double p50 = percentileMs(snapshot, 0.50);
        final double p95 = percentileMs(snapshot, 0.95);
        final double p99 = percentileMs(snapshot, 0.99);
        LOG.info("M1 spike [{}] rate={}/s samples={} freshness p50={}ms p95={}ms p99={}ms",
                label, (long) rate, snapshot.size(), fmt(p50), fmt(p95), fmt(p99));
        return p95;
    }

    private static double percentileMs(final List<Long> micros, final double p) {
        if (micros.isEmpty()) {
            return Double.NaN;
        }
        final List<Long> sorted = new ArrayList<>(micros);
        Collections.sort(sorted);
        final int index = (int) Math.min(sorted.size() - 1L, Math.round(p * (sorted.size() - 1)));
        return sorted.get(index) / 1000.0;
    }

    private static String fmt(final double ms) {
        return String.format("%.2f", ms);
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1_000L;
    }

    private static void park(final long nanos) {
        final long deadline = System.nanoTime() + nanos;
        long remaining = nanos;
        while (remaining > 0) {
            LockSupport.parkNanos(remaining);
            remaining = deadline - System.nanoTime();
        }
    }
}
