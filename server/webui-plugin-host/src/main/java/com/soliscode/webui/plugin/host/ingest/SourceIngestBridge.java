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
 * record up to its watermark (the {@code SnapshotProvider} contract). Per-key ordering is the plugin's
 * obligation (SubscriptionListener); cross-key calls may run concurrently, which the cache and publisher
 * both tolerate.
 */
public final class SourceIngestBridge implements SubscriptionListener {

    private final String tableId;
    private final LastValueCache cache;
    private final RecordPublisher publisher;

    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher) {
        this.tableId = Objects.requireNonNull(table, "table");
        this.cache = Objects.requireNonNull(lastValueCache, "lastValueCache");
        this.publisher = Objects.requireNonNull(recordPublisher, "recordPublisher");
    }

    public String tableId() {
        return tableId;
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

    private void emit(final RecordDelta delta) {
        cache.apply(delta);
        publisher.publish(delta, nowMicros());
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1_000L;
    }
}
