package com.soliscode.webui.monolith;

import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;
import com.soliscode.webui.view.MaterializedTable;

/**
 * Drains one source table's bus delta stream into its {@link MaterializedTable} and RECOVERS a detected
 * gap by re-snapshotting (#45): the transport never papers over loss, so on {@link RecordHandler#onGap}
 * the feed requests a point-in-time snapshot, applies it as a {@code Clear} + the snapshot rows, and
 * resubscribes from the snapshot's per-partition high-water so only post-snapshot deltas replay
 * (transport-spi.md §snapshot-then-deltas). This makes the materialized table — and therefore any virtual
 * table {@link MaterializedTable#tap tapping} it — self-heal across a gap rather than diverge silently.
 */
final class SourceTableFeed implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SourceTableFeed.class);

    private final Transport transport;
    private final String adapterGroup;
    private final String tableId;
    private final MaterializedTable target;
    private final AtomicBoolean recovering = new AtomicBoolean();
    private final RecordHandler handler = new RecordHandler() {
        @Override
        public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                final RecordDelta delta) {
            target.apply(delta);
        }

        @Override
        public void onClear() {
            target.apply(new RecordDelta.Clear());
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            log.warn("bus gap on {} partition {}: expected {} got {} — re-snapshotting",
                    tableId, partition, expectedSeq, gotSeq);
            recover();
        }

        @Override
        public void onStatus(final TableStatus status) {
            log.info("source status for {}: {}", tableId, status.state());
        }
    };
    private RecordSubscription subscription; // guarded by this

    SourceTableFeed(final Transport busTransport, final String group, final String table,
            final MaterializedTable materializedTarget) {
        this.transport = busTransport;
        this.adapterGroup = group;
        this.tableId = table;
        this.target = materializedTarget;
    }

    /** Begin draining the table's stream from the start (the demand-driven source replays catch-up). */
    void start() {
        replaceSubscription(transport.subscribeRecords(tableId, handler));
    }

    private void recover() {
        if (!recovering.compareAndSet(false, true)) {
            return; // a recovery is already in flight; the closed old subscription won't report more gaps
        }
        replaceSubscription(null); // stop the (lossy) stream before snapshotting
        transport.requestSnapshot(adapterGroup, tableId, new SnapshotRequest())
                .whenComplete((response, error) -> {
                    try {
                        if (error != null) {
                            // No snapshot available (e.g. the source is down) — resume the raw stream so the
                            // table keeps healing from live deltas rather than freezing.
                            log.warn("snapshot for {} failed; resuming the stream from start: {}",
                                    tableId, error.toString());
                            replaceSubscription(transport.subscribeRecords(tableId, handler));
                            return;
                        }
                        target.apply(new RecordDelta.Clear());
                        for (final TableRecord row : response.rows()) {
                            target.apply(new RecordDelta.Upsert(row.key(), row.fields()));
                        }
                        replaceSubscription(transport.subscribeRecords(
                                tableId, response.highWaterSeqByPartition(), handler));
                        log.info("re-snapshotted {} after a gap: {} rows, watermark {}",
                                tableId, response.rows().size(), response.highWaterSeqByPartition());
                    } finally {
                        recovering.set(false);
                    }
                });
    }

    /** Close any current subscription and install {@code next} (which may be {@code null} to just detach). */
    private synchronized void replaceSubscription(final RecordSubscription next) {
        if (subscription != null) {
            subscription.close();
        }
        subscription = next;
    }

    @Override
    public void close() {
        replaceSubscription(null);
    }
}
