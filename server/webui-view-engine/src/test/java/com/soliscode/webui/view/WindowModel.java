/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A faithful client-side reconstruction of a view's window from its {@link ViewDelta} stream — the
 * test counterpart that lets us assert the incremental engine output equals a from-scratch
 * recompute. Tracks each visible row's fields (Enter sets full, Patch merges) and absolute rank.
 */
final class WindowModel implements ViewDeltaSink {

    private final Map<RecordKey, FieldMap> fields = new HashMap<>();
    private final Map<RecordKey, Integer> rank = new HashMap<>();
    private long total;

    @Override
    public void onViewDelta(final ViewDelta delta) {
        switch (delta) {
            case ViewDelta.Enter enter -> {
                fields.put(enter.key(), enter.fields());
                rank.put(enter.key(), enter.rank());
            }
            case ViewDelta.Leave leave -> {
                fields.remove(leave.key());
                rank.remove(leave.key());
            }
            case ViewDelta.Move move -> rank.put(move.key(), move.toRank());
            case ViewDelta.Patch patch -> {
                fields.merge(patch.key(), patch.changed(), FieldMap::merge);
                rank.put(patch.key(), patch.rank());
            }
            case ViewDelta.TotalRows totalRows -> total = totalRows.total();
        }
    }

    long total() {
        return total;
    }

    FieldMap fieldsOf(final RecordKey key) {
        return fields.get(key);
    }

    /** The visible keys ordered by their last reported rank. */
    List<RecordKey> keys() {
        return rank.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
    }
}
