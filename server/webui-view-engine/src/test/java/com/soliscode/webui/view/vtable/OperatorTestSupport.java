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

    static RecordDelta delete(final String key) {
        return new RecordDelta.Delete(RecordKey.of(key));
    }
}
