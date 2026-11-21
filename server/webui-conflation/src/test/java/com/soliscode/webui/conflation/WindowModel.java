/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.ViewDelta;
import com.soliscode.webui.view.ViewDeltaSink;

/**
 * Client-side reconstruction of a view's window from a {@link ViewDelta} stream — used to assert
 * that the conflated stream converges to the same state as the un-conflated engine view.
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

    List<RecordKey> keys() {
        return rank.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
    }
}
