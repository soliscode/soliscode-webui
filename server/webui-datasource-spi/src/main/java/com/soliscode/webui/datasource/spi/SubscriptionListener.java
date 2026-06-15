package com.soliscode.webui.datasource.spi;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Plugin → host record stream for a SUBSCRIBE subscription (plugin-spi.md). The host assigns
 * downstream sequence numbers, so the plugin's only ordering obligation is: calls for the
 * <em>same key</em> must not run concurrently (per-key order is the plugin's; cross-key is free).
 */
public interface SubscriptionListener {

    /** A full row at {@code key} (insert or replace). */
    void onRecord(RecordKey key, FieldMap fields);

    /** Only the changed fields at {@code key}; the view engine maintains the whole row. */
    void onPatch(RecordKey key, FieldMap changed);

    /** Removes {@code key}. */
    void onDelete(RecordKey key);

    /** Resets the table; the host triggers the re-snapshot flow. */
    void onClear();
}
