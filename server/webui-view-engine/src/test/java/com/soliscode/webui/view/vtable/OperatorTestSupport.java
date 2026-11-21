/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/** Shared helpers for operator tests: feed an input delta stream and materialize the emitted output. */
final class OperatorTestSupport {

    private OperatorTestSupport() {
    }

    /** Apply {@code inputs} to {@code operator} and return the materialized (keyed last-value) output. */
    static Map<RecordKey, FieldMap> materializeOutput(final Operator operator, final List<RecordDelta> inputs) {
        final Map<RecordKey, FieldMap> output = new LinkedHashMap<>();
        final OperatorSink sink = delta -> apply(output, delta);
        for (final RecordDelta input : inputs) {
            operator.apply(input, sink);
        }
        return output;
    }

    /**
     * As {@link #materializeOutput} but checks the emitted stream itself: a {@code Delete} must target a
     * currently-present output key (no spurious deletes), and filter/project emit only
     * Upsert/Delete/Clear (never a downstream Patch). Catches stream-level defects that a final-state
     * comparison would mask.
     */
    static Map<RecordKey, FieldMap> materializeOutputStrict(final Operator operator,
            final List<RecordDelta> inputs) {
        final Map<RecordKey, FieldMap> output = new LinkedHashMap<>();
        final OperatorSink sink = delta -> {
            switch (delta) {
                case RecordDelta.Upsert upsert -> output.put(upsert.key(), upsert.fields());
                case RecordDelta.Delete deleteDelta -> {
                    if (output.remove(deleteDelta.key()) == null) {
                        throw new AssertionError("spurious Delete for absent key " + deleteDelta.key());
                    }
                }
                case RecordDelta.Clear ignored -> output.clear();
                case RecordDelta.Patch patch -> throw new AssertionError(
                        "operator emitted a Patch; filter/project emit Upsert/Delete/Clear only: " + patch);
            }
        };
        for (final RecordDelta input : inputs) {
            operator.apply(input, sink);
        }
        return output;
    }

    /** Materialize a delta stream directly into a keyed last-value map (the reference for comparisons). */
    static Map<RecordKey, FieldMap> materialize(final List<RecordDelta> deltas) {
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        for (final RecordDelta delta : deltas) {
            apply(rows, delta);
        }
        return rows;
    }

    static void apply(final Map<RecordKey, FieldMap> rows, final RecordDelta delta) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> rows.put(upsert.key(), upsert.fields());
            case RecordDelta.Patch patch -> rows.merge(patch.key(), patch.changed(), FieldMap::merge);
            case RecordDelta.Delete delete -> rows.remove(delete.key());
            case RecordDelta.Clear ignored -> rows.clear();
        }
    }

    static RecordDelta upsert(final String key, final long qty) {
        return new RecordDelta.Upsert(RecordKey.of(key), FieldMap.builder().int64("qty", qty).build());
    }

    static RecordDelta patch(final String key, final long qty) {
        return new RecordDelta.Patch(RecordKey.of(key), FieldMap.builder().int64("qty", qty).build());
    }

    static RecordDelta delete(final String key) {
        return new RecordDelta.Delete(RecordKey.of(key));
    }

    static RecordDelta clear() {
        return new RecordDelta.Clear();
    }
}
