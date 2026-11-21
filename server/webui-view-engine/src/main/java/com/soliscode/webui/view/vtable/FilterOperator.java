/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Filter operator (doc 06): a predicate on a row's fields. A row that newly satisfies the predicate is
 * emitted as an {@code Upsert}; one that stops satisfying it (because it changed or was deleted) is
 * emitted as a {@code Delete}. It tracks only the set of currently-passing keys; the predicate is
 * supplied by the caller (the metadata→operator factory compiles it from the CEL {@code expr}).
 */
public final class FilterOperator extends SingleInputOperator {

    private final Predicate<FieldMap> predicate;
    private final Set<RecordKey> passing = new HashSet<>();

    /**
     * Creates the operator.
     *
     * @param rowPredicate the test a full input row must pass to be emitted
     */
    public FilterOperator(final Predicate<FieldMap> rowPredicate) {
        this.predicate = Objects.requireNonNull(rowPredicate, "rowPredicate");
    }

    @Override
    protected void onRow(final RecordKey key, final FieldMap row, final OperatorSink out) {
        if (predicate.test(row)) {
            passing.add(key);
            out.emit(new RecordDelta.Upsert(key, row));   // last-value: emit the full row on every pass
        } else if (passing.remove(key)) {
            out.emit(new RecordDelta.Delete(key));        // it had been passing and now leaves the set
        }
    }

    @Override
    protected void onRemove(final RecordKey key, final OperatorSink out) {
        if (passing.remove(key)) {
            out.emit(new RecordDelta.Delete(key));
        }
    }

    @Override
    protected void onClear(final OperatorSink out) {
        passing.clear();
        out.emit(new RecordDelta.Clear());
    }
}
