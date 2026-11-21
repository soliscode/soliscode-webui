/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Plugin → host record stream for a SUBSCRIBE subscription (plugin-spi.md). The host assigns
 * downstream sequence numbers, so the plugin's only ordering obligation is: calls for the
 * <em>same key</em> must not run concurrently (per-key order is the plugin's; cross-key is free).
 */
public interface SubscriptionListener {

    /**
     * A full row at {@code key} (insert or replace).
     *
     * @param key    the row's key
     * @param fields every field of the row
     */
    void onRecord(RecordKey key, FieldMap fields);

    /**
     * Only the changed fields at {@code key}; the view engine maintains the whole row.
     *
     * @param key     the row's key
     * @param changed the fields that changed, with their new values
     */
    void onPatch(RecordKey key, FieldMap changed);

    /**
     * Removes {@code key}.
     *
     * <p>On a SCOPED table, only a row this subscription's scope holds (ADR-0035 §3, #241): every
     * scope of a table shares one server-side store, so a delete for a key another scope holds is
     * dropped rather than obeyed. A delete for a key the server does not hold is still delivered —
     * a client may be holding it.
     *
     * @param key the key of the row to remove
     */
    void onDelete(RecordKey key);

    /**
     * Resets the table; the host triggers the re-snapshot flow.
     *
     * <p><strong>Unscoped tables only</strong> (#241). A Clear carries no key and no scope — not
     * here, not in the record stream, not on the wire — and its effect is table-wide at every layer,
     * ending at every client subscribed to the table whatever scope it asked for. There is therefore
     * no way to express "reset my scope", and a Clear from a subscription that was opened WITH a scope
     * is dropped with a warning rather than applied to everyone. A scoped source that needs to retract
     * rows deletes them.
     */
    void onClear();
}
