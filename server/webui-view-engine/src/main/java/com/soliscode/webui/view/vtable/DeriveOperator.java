/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Derive operator (doc 06 §Virtual table model): adds computed columns to each row, evaluated from the
 * full (original) input row via the supplied (CEL-compiled) expressions. A row change re-emits the row
 * with its derived columns as an {@code Upsert} (last-value); a removal passes through as a
 * {@code Delete}. A derived column whose expression returns {@code null} is omitted from that row; a
 * derived id <em>fully replaces</em> an input column of the same id — including being omitted when the
 * expression is null (the stale input value never leaks through). Expressions see only input columns,
 * not each other's outputs.
 */
public final class DeriveOperator extends SingleInputOperator {

    private final List<DerivedColumn> derived;
    private final Set<String> derivedIds;

    /**
     * Creates the operator.
     *
     * @param derivedColumns the columns to compute and add to each row
     * @throws IllegalArgumentException if the list is empty
     */
    public DeriveOperator(final List<DerivedColumn> derivedColumns) {
        this.derived = List.copyOf(Objects.requireNonNull(derivedColumns, "derivedColumns"));
        if (derived.isEmpty()) {
            throw new IllegalArgumentException("derive must define at least one column");
        }
        this.derivedIds = derived.stream().map(DerivedColumn::id).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void onRow(final RecordKey key, final FieldMap row, final OperatorSink out) {
        final FieldMap.Builder enriched = FieldMap.builder();
        // Copy input columns except those a derive replaces — so a null-valued override omits the column
        // rather than leaking the stale input value.
        for (final String column : row.columns()) {
            if (!derivedIds.contains(column)) {
                enriched.put(column, Objects.requireNonNull(row.get(column),
                        "a FieldMap holds no null values, and column comes from its own columns()"));
            }
        }
        for (final DerivedColumn column : derived) {
            final Object value = column.expression().apply(row);
            if (value != null) {
                enriched.put(column.id(), value);
            }
        }
        out.emit(new RecordDelta.Upsert(key, enriched.build()));
    }

    @Override
    protected void onRemove(final RecordKey key, final OperatorSink out) {
        out.emit(new RecordDelta.Delete(key));
    }
}
