/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.List;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Project operator (doc 06): narrows each row to a selected set of columns, preserving keys. A row
 * change re-emits the projected row as an {@code Upsert} (last-value); a removal passes through as a
 * {@code Delete}. Derived columns (CEL expressions) are added by the separate derive operator.
 */
public final class ProjectOperator extends SingleInputOperator {

    private final List<String> columns;

    /**
     * Creates the operator.
     *
     * @param projectedColumns the columns each output row keeps; a column absent from the input row is omitted
     * @throws IllegalArgumentException if the list is empty
     */
    public ProjectOperator(final List<String> projectedColumns) {
        this.columns = List.copyOf(Objects.requireNonNull(projectedColumns, "projectedColumns"));
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("project must select at least one column");
        }
    }

    @Override
    protected void onRow(final RecordKey key, final FieldMap row, final OperatorSink out) {
        out.emit(new RecordDelta.Upsert(key, project(row)));
    }

    @Override
    protected void onRemove(final RecordKey key, final OperatorSink out) {
        out.emit(new RecordDelta.Delete(key));
    }

    private FieldMap project(final FieldMap row) {
        final FieldMap.Builder projected = FieldMap.builder();
        for (final String column : columns) {
            final Object value = row.get(column);
            if (value != null) {
                projected.put(column, value);
            }
        }
        return projected.build();
    }
}
