package com.soliscode.webui.monolith;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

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
 * (transport-spi.md §snapshot-then-deltas). This makes the materialized table — and any virtual table
 * {@link MaterializedTable#tap tapping} it — self-heal across a gap rather than diverge silently.
 *
 * <p>Robust for the ASYNC (Kafka) transport, whose {@code onGap} is followed by the gap record's own
 * {@code onDelta} and whose {@code close()} joins the delivery thread. Each subscription is a generation
 * bound to an {@code epoch}; a recovery bumps the epoch, so every stale-generation callback (the trailing
 * onDelta, any late delivery) is fenced OFF rather than applied after the snapshot reset. The old
 * subscription is closed from the snapshot-completion thread (never the delivery thread, so no self-join),
 * and the snapshot request is time-bounded so a hung request can't freeze the table.
 */
final class SourceTableFeed implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SourceTableFeed.class);
    private static final long SNAPSHOT_TIMEOUT_SECONDS = 10;

    private final Transport transport;
    private final String adapterGroup;
    private final String tableId;
    private final MaterializedTable target;
    // The current generation. A callback from a handler bound to a stale epoch is ignored — this fences the
    // old subscription's trailing/late deltas from applying after a recovery reset.
    private final AtomicLong epoch = new AtomicLong();
    private final AtomicBoolean recovering = new AtomicBoolean();
    private volatile boolean closed;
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
        subscribe(Map.of());
    }

    private void recover() {
        if (!recovering.compareAndSet(false, true)) {
            return; // a recovery is already running; the stale generation's further gaps are fenced anyway
        }
        // Fence the current generation NOW, so the gap record's trailing onDelta (Kafka delivers onGap then
        // onDelta) and any other late delivery from the old subscription are ignored, not applied after the
        // snapshot. The old subscription is left running until the snapshot completes and is then closed off
        // the delivery thread (avoiding Kafka's self-join).
        epoch.incrementAndGet();
        transport.requestSnapshot(adapterGroup, tableId, new SnapshotRequest())
                .toCompletableFuture()
                .orTimeout(SNAPSHOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .whenComplete((response, error) -> {
                    try {
                        if (closed) {
                            return;
                        }
                        if (error != null) {
                            // No snapshot (source down / request timed out): resume the raw stream so the
                            // table keeps healing from live deltas rather than freezing.
                            log.warn("snapshot for {} failed; resuming the stream from start: {}",
                                    tableId, error.toString());
                            subscribe(Map.of());
                            return;
                        }
                        target.apply(new RecordDelta.Clear());
                        for (final TableRecord row : response.rows()) {
                            target.apply(new RecordDelta.Upsert(row.key(), row.fields()));
                        }
                        subscribe(response.highWaterSeqByPartition());
                        log.info("re-snapshotted {} after a gap: {} rows, watermark {}",
                                tableId, response.rows().size(), response.highWaterSeqByPartition());
                    } finally {
                        recovering.set(false);
                    }
                });
    }

    /** Subscribe a fresh generation from {@code watermark} and close the prior subscription (off-delivery). */
    private synchronized void subscribe(final Map<Integer, Long> watermark) {
        if (closed) {
            return; // a concurrent close() won the race — do not (re-)install a subscription
        }
        final long generation = epoch.get();
        final RecordSubscription next = transport.subscribeRecords(tableId, watermark, handler(generation));
        if (subscription != null) {
            subscription.close();
        }
        subscription = next;
    }

    /** A record handler bound to {@code generation}; its callbacks are fenced once the epoch moves past it. */
    private RecordHandler handler(final long generation) {
        return new RecordHandler() {
            @Override
            public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                    final RecordDelta delta) {
                if (generation == epoch.get()) {
                    target.apply(delta);
                }
            }

            @Override
            public void onClear() {
                if (generation == epoch.get()) {
                    target.apply(new RecordDelta.Clear());
                }
            }

            @Override
            public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
                if (generation != epoch.get()) {
                    return; // a stale generation's gap — the current generation is already (re)established
                }
                log.warn("bus gap on {} partition {}: expected {} got {} — re-snapshotting",
                        tableId, partition, expectedSeq, gotSeq);
                recover();
            }

            @Override
            public void onStatus(final TableStatus status) {
                log.info("source status for {}: {}", tableId, status.state());
            }
        };
    }

    @Override
    public void close() {
        closed = true;
        epoch.incrementAndGet(); // fence any in-flight generation so a late callback / recovery is a no-op
        synchronized (this) {
            if (subscription != null) {
                subscription.close();
                subscription = null;
            }
        }
    }
}
