package com.soliscode.webui.plugin.host.ingest;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.transport.spi.RecordPublisher;

/**
 * Bridges a plugin's {@link SubscriptionListener} callbacks to the Internal Bus (plugin-host.md):
 * normalizes each callback into a {@link RecordDelta} and publishes it through the table's
 * {@link RecordPublisher} (the transport assigns the per-(table,partition) seq), while keeping the
 * {@link LastValueCache} that backs snapshot serving in step.
 *
 * <p>Each record updates the cache <em>before</em> it is published, so the cache never lags the
 * transport's seq counters — a snapshot taken concurrently with ingest still reflects every emitted
 * record up to its watermark (the {@code SnapshotProvider} contract). The cache-then-publish pair is
 * serialized on a {@code writeLock} so it is atomic against a table-wide {@code Clear}: without that, a
 * keyed emit could clear-the-cache then publish (a different thread's {@code onClear} slipping in
 * between), leaving a record counted in the watermark but absent from the rows — lost on resume.
 * (Per-key ordering is the plugin's obligation; the SPI leaves keyless {@code onClear} free to race
 * keyed calls, so the host draws the barrier.)
 *
 * <p>A bridge is bound to one plugin instance's subscription. When that instance leaves service (restart
 * or stop) the host {@link #detach() detaches} the bridge, after which every callback is dropped — so an
 * abandoned/hung instance that keeps ticking cannot publish stale records over its replacement. Sharing
 * one {@code writeLock} across all bridges of a table makes that fence airtight: cache writes are
 * serialized table-wide, so at most one already-in-flight emit can complete after {@code detach()} (a
 * benign late record, idempotent under keyed last-value), and a fenced bridge never writes concurrently
 * with the fresh instance's bridge. Pass a per-table shared lock for that; the single-arg lock (the
 * default ctor) is for a standalone bridge with no replacement.
 */
public final class SourceIngestBridge implements SubscriptionListener {

    private final String tableId;
    private final LastValueCache cache;
    private final RecordPublisher publisher;
    private final Object writeLock;
    // The active singleton tenure's lease epoch (issue #44), stamped on every published record so a
    // subscriber fences a superseded holder's records; 0 for a non-singleton source (unfenced). Constant
    // for the bridge's life — a new tenure is always a fresh bridge (one-shot activation).
    private final long leaseEpoch;
    private volatile boolean detached;

    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher) {
        this(table, lastValueCache, recordPublisher, new Object(), 0L);
    }

    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher, final Object tableWriteLock) {
        this(table, lastValueCache, recordPublisher, tableWriteLock, 0L);
    }

    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher, final Object tableWriteLock, final long tenureLeaseEpoch) {
        this.tableId = Objects.requireNonNull(table, "table");
        this.cache = Objects.requireNonNull(lastValueCache, "lastValueCache");
        this.publisher = Objects.requireNonNull(recordPublisher, "recordPublisher");
        this.writeLock = Objects.requireNonNull(tableWriteLock, "tableWriteLock");
        this.leaseEpoch = tenureLeaseEpoch;
    }

    public String tableId() {
        return tableId;
    }

    /**
     * Fence this bridge: subsequent callbacks are dropped (the bound instance is leaving service). Cheap
     * and non-blocking — it never waits on the {@code writeLock}, so it is safe to call from the
     * supervisor's transition path. Idempotent.
     */
    public void detach() {
        detached = true;
    }

    @Override
    public void onRecord(final RecordKey key, final FieldMap fields) {
        emit(new RecordDelta.Upsert(key, fields));
    }

    @Override
    public void onPatch(final RecordKey key, final FieldMap changed) {
        emit(new RecordDelta.Patch(key, changed));
    }

    @Override
    public void onDelete(final RecordKey key) {
        emit(new RecordDelta.Delete(key));
    }

    @Override
    public void onClear() {
        emit(new RecordDelta.Clear());
    }

    // Serialized on the shared writeLock so cache-apply + publish is atomic against a concurrent Clear
    // (see class javadoc) and against another bridge of the same table. The detached check is inside the
    // lock so a fence applies the moment no in-flight emit holds it.
    private void emit(final RecordDelta delta) {
        synchronized (writeLock) {
            if (detached) {
                return;
            }
            cache.apply(delta);
            publisher.publish(delta, nowMicros(), leaseEpoch);
        }
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1_000L;
    }
}
