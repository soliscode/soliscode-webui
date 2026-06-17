package com.soliscode.webui.view.vtable;

import java.util.HashMap;
import java.util.Map;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Base for single-input operators (filter, project, derive) whose output is a function of the current
 * full input row per key. It materializes the input table — applying {@code Upsert}/{@code Patch}/
 * {@code Delete}/{@code Clear} — so subclasses always see the <em>whole</em> row (a {@code Patch} carries
 * only changed columns), then react to the resulting per-key change.
 */
public abstract class SingleInputOperator implements Operator {

    private final Map<RecordKey, FieldMap> input = new HashMap<>();

    @Override
    public final void apply(final RecordDelta delta, final OperatorSink out) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> {
                input.put(upsert.key(), upsert.fields());
                onRow(upsert.key(), upsert.fields(), out);
            }
            case RecordDelta.Patch patch -> {
                // Merge changed columns onto the materialized row so the subclass sees the full row.
                final FieldMap full = input.merge(patch.key(), patch.changed(), FieldMap::merge);
                onRow(patch.key(), full, out);
            }
            case RecordDelta.Delete delete -> {
                if (input.remove(delete.key()) != null) {
                    onRemove(delete.key(), out);
                }
            }
            case RecordDelta.Clear ignored -> {
                input.clear();
                onClear(out);
            }
        }
    }

    /** The full current row for {@code key} changed (insert or update). */
    protected abstract void onRow(RecordKey key, FieldMap row, OperatorSink out);

    /** The row for {@code key} was removed from the input. */
    protected abstract void onRemove(RecordKey key, OperatorSink out);

    /** The input was reset; by default forward a {@code Clear} downstream. */
    protected void onClear(final OperatorSink out) {
        out.emit(new RecordDelta.Clear());
    }
}
