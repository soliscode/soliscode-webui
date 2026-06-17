package com.soliscode.webui.view.vtable;

import java.util.List;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Derive operator (doc 06 §Virtual table model): adds computed columns to each row, evaluated from the
 * full row via the supplied (CEL-compiled) expressions. A row change re-emits the row with its derived
 * columns as an {@code Upsert} (last-value); a removal passes through as a {@code Delete}. A derived
 * column whose expression returns {@code null} is omitted from that row; a derived id equal to an input
 * column overrides it (project/select decides the final column set).
 */
public final class DeriveOperator extends SingleInputOperator {

    private final List<DerivedColumn> derived;

    public DeriveOperator(final List<DerivedColumn> derivedColumns) {
        this.derived = List.copyOf(Objects.requireNonNull(derivedColumns, "derivedColumns"));
        if (derived.isEmpty()) {
            throw new IllegalArgumentException("derive must define at least one column");
        }
    }

    @Override
    protected void onRow(final RecordKey key, final FieldMap row, final OperatorSink out) {
        final FieldMap.Builder enriched = FieldMap.builder();
        for (final String column : row.columns()) {
            enriched.put(column, row.get(column));
        }
        for (final DerivedColumn column : derived) {
            final Object value = column.expression().apply(row);
            if (value != null) {
                enriched.put(column.id(), value);   // overrides an input column of the same id
            }
        }
        out.emit(new RecordDelta.Upsert(key, enriched.build()));
    }

    @Override
    protected void onRemove(final RecordKey key, final OperatorSink out) {
        out.emit(new RecordDelta.Delete(key));
    }
}
