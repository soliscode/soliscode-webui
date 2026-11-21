/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Keyed stream-table (left-outer) join (doc 06 §Virtual table model, MVP): the streaming left side is
 * enriched with selected columns of a matching row from the materialized right side, looked up by the
 * {@code on} key. Output rows are keyed by the left key — every left row is emitted (enriched when a
 * right match exists, plain otherwise), so this preserves the left stream's cardinality; n-way joins are
 * built by chaining.
 *
 * <p>It is a two-input operator: the left pipeline feeds {@link #applyLeft} and the right table feeds
 * {@link #applyRight}, both emitting to the same downstream sink. A left change re-emits that row; a right
 * change re-emits every left row whose join key matches (its enrichment changed). The right side is
 * assumed unique per join key (it is a table lookup); a duplicate join key on the right keeps the latest.
 * Not thread-safe; the View Engine drives one virtual table on a single thread.
 */
public final class JoinOperator {

    private final List<JoinOn> on;
    private final Map<String, String> select;   // output column → right column

    // Left side: materialized rows, each left key's current join value, and the reverse index by join value.
    private final Map<RecordKey, FieldMap> leftRows = new HashMap<>();
    // Keyed exactly as leftRows is: the two are written, removed and cleared together.
    private final Map<RecordKey, String> leftJoinValue = new HashMap<>();
    private final Map<String, Set<RecordKey>> leftByJoin = new HashMap<>();

    // Right side: materialized rows, each right key's current join value, and per-join-value candidate rows
    // (insertion-ordered) so a duplicate join value resolves to the most recent and survives a peer's
    // deletion — the lookup is the last candidate, not a single overwritten slot.
    private final Map<RecordKey, FieldMap> rightRows = new HashMap<>();
    // Keyed exactly as rightRows is: the two are written, removed and cleared together.
    private final Map<RecordKey, String> rightKeyToJoin = new HashMap<>();
    private final Map<String, LinkedHashMap<RecordKey, FieldMap>> rightCandidates = new HashMap<>();

    /**
     * Creates the operator.
     *
     * @param joinOn        the equality pairs that form the join key, in key order
     * @param selectColumns the right columns copied onto a matched left row, as output column → right column
     * @throws IllegalArgumentException if {@code joinOn} is empty
     */
    public JoinOperator(final List<JoinOn> joinOn, final Map<String, String> selectColumns) {
        this.on = List.copyOf(Objects.requireNonNull(joinOn, "joinOn"));
        this.select = Map.copyOf(Objects.requireNonNull(selectColumns, "selectColumns"));
        if (on.isEmpty()) {
            throw new IllegalArgumentException("join needs at least one 'on' column pair");
        }
    }

    /**
     * Apply a delta from the streaming left input.
     *
     * @param delta the left-side change; a {@code Patch} is merged onto the left row already held
     * @param out   receives the re-emitted (enriched) left row, its {@code Delete}, or a {@code Clear}
     */
    public void applyLeft(final RecordDelta delta, final OperatorSink out) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> onLeftRow(upsert.key(), upsert.fields(), out);
            case RecordDelta.Patch patch -> onLeftRow(patch.key(),
                    leftRows.getOrDefault(patch.key(), FieldMap.empty()).merge(patch.changed()), out);
            case RecordDelta.Delete delete -> onLeftDelete(delete.key(), out);
            case RecordDelta.Clear ignored -> {
                leftRows.clear();
                leftJoinValue.clear();
                leftByJoin.clear();
                out.emit(new RecordDelta.Clear());
            }
        }
    }

    /**
     * Apply a delta from the materialized right (lookup) input.
     *
     * @param delta the right-side change; a {@code Patch} is merged onto the right row already held
     * @param out   receives an {@code Upsert} of every left row whose join key matches the right row's old
     *              or new join key (of every left row, on a {@code Clear})
     */
    public void applyRight(final RecordDelta delta, final OperatorSink out) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> onRightRow(upsert.key(), upsert.fields(), out);
            case RecordDelta.Patch patch -> onRightRow(patch.key(),
                    rightRows.getOrDefault(patch.key(), FieldMap.empty()).merge(patch.changed()), out);
            case RecordDelta.Delete delete -> onRightDelete(delete.key(), out);
            case RecordDelta.Clear ignored -> {
                final List<RecordKey> affected = new ArrayList<>(leftRows.keySet());
                rightRows.clear();
                rightKeyToJoin.clear();
                rightCandidates.clear();
                affected.forEach(leftKey -> reemitLeft(leftKey, out));   // all matches lost
            }
        }
    }

    private void onLeftRow(final RecordKey leftKey, final FieldMap leftRow, final OperatorSink out) {
        final String newJoin = joinValue(leftRow, JoinOn::leftColumn);
        final String oldJoin = leftJoinValue.get(leftKey);
        if (oldJoin != null && !oldJoin.equals(newJoin)) {
            unindexLeft(leftKey, oldJoin);
        }
        leftRows.put(leftKey, leftRow);
        leftJoinValue.put(leftKey, newJoin);
        leftByJoin.computeIfAbsent(newJoin, j -> new HashSet<>()).add(leftKey);
        out.emit(new RecordDelta.Upsert(leftKey, enrich(leftRow, rightMatch(newJoin))));
    }

    private void onLeftDelete(final RecordKey leftKey, final OperatorSink out) {
        if (leftRows.remove(leftKey) != null) {
            unindexLeft(leftKey, Objects.requireNonNull(leftJoinValue.remove(leftKey),
                    "a left row has a join value"));
            out.emit(new RecordDelta.Delete(leftKey));
        }
    }

    private void onRightRow(final RecordKey rightKey, final FieldMap rightRow, final OperatorSink out) {
        final String newJoin = joinValue(rightRow, JoinOn::rightColumn);
        final String oldJoin = rightKeyToJoin.get(rightKey);
        rightRows.put(rightKey, rightRow);
        rightKeyToJoin.put(rightKey, newJoin);
        if (oldJoin != null && !oldJoin.equals(newJoin)) {
            removeCandidate(oldJoin, rightKey);
            reemitMatching(oldJoin, out);   // left rows that matched the old key value may lose/change match
        }
        putCandidate(newJoin, rightKey, rightRow);
        reemitMatching(newJoin, out);
    }

    private void onRightDelete(final RecordKey rightKey, final OperatorSink out) {
        if (rightRows.remove(rightKey) != null) {
            final String joinValue = Objects.requireNonNull(rightKeyToJoin.remove(rightKey),
                    "a right row has a join value");
            removeCandidate(joinValue, rightKey);   // a surviving candidate (if any) is promoted
            reemitMatching(joinValue, out);
        }
    }

    /** Add/refresh this right key as the most-recent candidate for {@code joinValue} (the lookup winner). */
    private void putCandidate(final String joinValue, final RecordKey rightKey, final FieldMap rightRow) {
        final LinkedHashMap<RecordKey, FieldMap> candidates =
                rightCandidates.computeIfAbsent(joinValue, j -> new LinkedHashMap<>());
        candidates.remove(rightKey);          // re-insert at the end so the latest update is the winner
        candidates.put(rightKey, rightRow);
    }

    private void removeCandidate(final String joinValue, final RecordKey rightKey) {
        final LinkedHashMap<RecordKey, FieldMap> candidates = rightCandidates.get(joinValue);
        if (candidates != null) {
            candidates.remove(rightKey);
            if (candidates.isEmpty()) {
                rightCandidates.remove(joinValue);
            }
        }
    }

    /** The current right row for a join value (the most-recent candidate), or null if none. */
    private @Nullable FieldMap rightMatch(final String joinValue) {
        final LinkedHashMap<RecordKey, FieldMap> candidates = rightCandidates.get(joinValue);
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        FieldMap last = null;
        for (final FieldMap row : candidates.values()) {
            last = row;
        }
        return last;
    }

    private void unindexLeft(final RecordKey leftKey, final String joinValue) {
        final Set<RecordKey> keys = leftByJoin.get(joinValue);
        if (keys != null) {
            keys.remove(leftKey);
            if (keys.isEmpty()) {
                leftByJoin.remove(joinValue);
            }
        }
    }

    /** Re-emit every left row whose join key is {@code joinValue} (its right enrichment changed). */
    private void reemitMatching(final String joinValue, final OperatorSink out) {
        for (final RecordKey leftKey : leftByJoin.getOrDefault(joinValue, Set.of())) {
            reemitLeft(leftKey, out);
        }
    }

    private void reemitLeft(final RecordKey leftKey, final OperatorSink out) {
        // Every caller passes a key of leftRows (directly, or through leftByJoin, which indexes them).
        final FieldMap leftRow = Objects.requireNonNull(leftRows.get(leftKey), "re-emitted key is a left row");
        final String joinValue = Objects.requireNonNull(leftJoinValue.get(leftKey), "a left row has a join value");
        out.emit(new RecordDelta.Upsert(leftKey, enrich(leftRow, rightMatch(joinValue))));
    }

    /** Left row plus the selected right columns when a right match exists (left-outer). */
    private FieldMap enrich(final FieldMap leftRow, final @Nullable FieldMap rightRow) {
        final FieldMap.Builder enriched = FieldMap.builder();
        for (final String column : leftRow.columns()) {
            enriched.put(column, Objects.requireNonNull(leftRow.get(column),
                    "a FieldMap holds no null values, and column comes from its own columns()"));
        }
        if (rightRow != null) {
            select.forEach((outColumn, rightColumn) -> {
                final Object value = rightRow.get(rightColumn);
                if (value != null) {
                    enriched.put(outColumn, value);
                }
            });
        }
        return enriched.build();
    }

    private String joinValue(final FieldMap row, final Function<JoinOn, String> side) {
        final List<Object> values = new ArrayList<>(on.size());
        for (final JoinOn pair : on) {
            values.add(row.get(side.apply(pair)));
        }
        return Keys.composite(values).value();
    }
}
