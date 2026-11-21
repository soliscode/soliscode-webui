/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

/** A downstream {@link SubscriptionListener} that records what the throttle forwards, in order. */
final class RecordingListener implements SubscriptionListener {

    final List<RecordDelta> published = new ArrayList<>();

    @Override
    public void onRecord(final RecordKey key, final FieldMap fields) {
        published.add(new RecordDelta.Upsert(key, fields));
    }

    @Override
    public void onPatch(final RecordKey key, final FieldMap changed) {
        published.add(new RecordDelta.Patch(key, changed));
    }

    @Override
    public void onDelete(final RecordKey key) {
        published.add(new RecordDelta.Delete(key));
    }

    @Override
    public void onClear() {
        published.add(new RecordDelta.Clear());
    }
}
