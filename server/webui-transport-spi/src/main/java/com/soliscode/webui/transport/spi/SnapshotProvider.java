package com.soliscode.webui.transport.spi;

import java.util.List;

import com.soliscode.webui.common.record.TableRecord;

/**
 * Adapter-side supplier of a table's snapshot rows (transport-spi.md §Snapshots). In the plugin host
 * this is the stream-built last-value cache (or a plugin's {@code snapshot()}); it returns only the
 * rows — the transport stamps the per-partition watermark from its own seq counters, so the provider
 * never deals with sequence numbers (plugin-host.md §Snapshot service).
 */
@FunctionalInterface
public interface SnapshotProvider {

    /** The current keyed last-value rows for the table. Must reflect every record emitted so far. */
    List<TableRecord> rows(SnapshotRequest request);
}
