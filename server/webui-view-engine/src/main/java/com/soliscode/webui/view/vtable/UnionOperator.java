/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A schema-aligned merge of N inputs (view-engine.md §Virtual table DAG). Inputs are precedence-ordered
 * (index 0 highest): for a key present in more than one input, the lowest input index wins and its row is the
 * merged output row. State per key is the {@code inputIndex → row} map of every input that currently holds
 * the key (the "per-input key tag"), sorted so the winner is the first entry.
 *
 * <p>Incremental: a non-winning input's change emits nothing; a winning input's change re-emits the row; a
 * winning input's delete falls back to the next input (or a {@code Delete} when the key leaves every input).
 * A per-input {@code Clear} drops only that input's rows and re-derives each affected key's winner — it is
 * NOT a clear of the merged output, since the other inputs keep their rows. Single-threaded, like the other
 * operators (the View Engine evaluates one virtual table on one thread).
 */
public final class UnionOperator {

    private final Map<RecordKey, NavigableMap<Integer, FieldMap>> byKey = new HashMap<>();

    /** Creates the operator with no rows from any input. */
    public UnionOperator() {
    }

    /**
     * Apply a delta from input {@code index} (0 = highest precedence), emitting merged-output deltas.
     *
     * @param index the input the delta came from; a lower index takes precedence
     * @param delta the change to that input; a {@code Patch} is merged onto that input's row for the key
     * @param out   receives the merged-output deltas
     */
    public void applyInput(final int index, final RecordDelta delta, final OperatorSink out) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> put(index, upsert.key(), upsert.fields(), out);
            case RecordDelta.Patch patch -> {
                final NavigableMap<Integer, FieldMap> perInput = byKey.get(patch.key());
                final FieldMap previous = perInput == null ? null : perInput.get(index);
                put(index, patch.key(), previous == null ? patch.changed() : previous.merge(patch.changed()), out);
            }
            case RecordDelta.Delete delete -> remove(index, delete.key(), out);
            case RecordDelta.Clear ignored -> clearInput(index, out);
        }
    }

    private void put(final int index, final RecordKey key, final FieldMap row, final OperatorSink out) {
        final NavigableMap<Integer, FieldMap> perInput = byKey.computeIfAbsent(key, k -> new TreeMap<>());
        perInput.put(index, row);
        if (perInput.firstKey() == index) { // this input is (now) the winner → its row is the output row
            out.emit(new RecordDelta.Upsert(key, row));
        }
    }

    private void remove(final int index, final RecordKey key, final OperatorSink out) {
        final NavigableMap<Integer, FieldMap> perInput = byKey.get(key);
        if (perInput == null || !perInput.containsKey(index)) {
            return; // that input had no row for this key — nothing to emit
        }
        final boolean wasWinner = perInput.firstKey() == index;
        perInput.remove(index);
        if (perInput.isEmpty()) {
            byKey.remove(key);
            out.emit(new RecordDelta.Delete(key)); // the last contributor left → the key leaves the output
        } else if (wasWinner) {
            out.emit(new RecordDelta.Upsert(key, perInput.firstEntry().getValue())); // fall back to the next input
        }
    }

    private void clearInput(final int index, final OperatorSink out) {
        final Iterator<Map.Entry<RecordKey, NavigableMap<Integer, FieldMap>>> it = byKey.entrySet().iterator();
        while (it.hasNext()) {
            final Map.Entry<RecordKey, NavigableMap<Integer, FieldMap>> entry = it.next();
            final NavigableMap<Integer, FieldMap> perInput = entry.getValue();
            if (!perInput.containsKey(index)) {
                continue;
            }
            final boolean wasWinner = perInput.firstKey() == index;
            perInput.remove(index);
            if (perInput.isEmpty()) {
                it.remove();
                out.emit(new RecordDelta.Delete(entry.getKey()));
            } else if (wasWinner) {
                out.emit(new RecordDelta.Upsert(entry.getKey(), perInput.firstEntry().getValue()));
            }
        }
    }
}
