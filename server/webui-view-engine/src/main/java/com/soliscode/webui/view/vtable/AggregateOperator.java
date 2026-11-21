/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.FieldValues;

/**
 * Group-by aggregate operator (doc 06 §Virtual table model) in two families: the ADDITIVE functions
 * (sum / count / avg), maintained incrementally from per-group running totals + counts, and the
 * INDEXED ones (last / min / max, #135), which return a value that already exists in a row and so
 * keep a per-group ordered index — when the row holding the answer leaves or changes, the answer
 * must come from the remaining members. The output table is keyed by the {@code groupBy} columns;
 * each output row carries the group's column values plus one column per {@link AggregateSpec}.
 *
 * <p>Each input row contributes to exactly one group (derived from its {@code groupBy} values). When
 * a row changes, its old contribution is subtracted from its previous group and its new one added
 * to its current group; a group whose last member leaves (member count reaches zero) is emitted as a
 * {@code Delete}. A single input update can emit two group rows (the row migrating between groups).
 * Extends {@link SingleInputOperator} for full-row input materialization; emits group-keyed deltas.
 *
 * <p>Null aggregate inputs are ignored (SQL semantics): they contribute nothing to a sum and are not
 * counted in an average's denominator (though they still count as group members for {@code COUNT}). Sums
 * accumulate as {@link BigDecimal} and are emitted in the aggregate's declared {@link AggregateType}
 * (deterministic, not learned from data); a {@code LONG} conversion is exact, so an overflow fails loudly
 * rather than silently wrapping.
 */
public final class AggregateOperator extends SingleInputOperator {

    /**
     * The constant every arrival-ordered LAST files under: its sequence stamp alone orders it. It is
     * a {@code Boolean} deliberately — {@link FieldValues} compares same-class {@link Comparable}s
     * naturally, whereas a bare {@code new Object()} would fall through to the {@code toString()}
     * arm and order by identity hash, i.e. non-deterministically.
     */
    private static final Object ARRIVAL_ORDER = true;

    private final List<String> groupBy;
    private final List<AggregateSpec> aggregates;

    private final Map<RecordKey, Member> members = new LinkedHashMap<>();
    private final Map<RecordKey, GroupState> groups = new LinkedHashMap<>();
    /** One per-operator counter; a long cannot overflow at any plausible update rate. */
    private long sequence;

    /**
     * Creates the operator.
     *
     * @param groupByColumns the input columns whose values key each output group row, in key order
     * @param aggregateSpecs the aggregate output columns each group row carries
     * @throws IllegalArgumentException if either list is empty
     */
    public AggregateOperator(final List<String> groupByColumns, final List<AggregateSpec> aggregateSpecs) {
        this.groupBy = List.copyOf(Objects.requireNonNull(groupByColumns, "groupByColumns"));
        this.aggregates = List.copyOf(Objects.requireNonNull(aggregateSpecs, "aggregateSpecs"));
        if (groupBy.isEmpty()) {
            throw new IllegalArgumentException("aggregate needs at least one group-by column");
        }
        if (aggregates.isEmpty()) {
            throw new IllegalArgumentException("aggregate needs at least one aggregate column");
        }
    }

    @Override
    protected void onRow(final RecordKey key, final FieldMap row, final OperatorSink out) {
        final RecordKey newGroup = groupKey(row);
        final Map<String, BigDecimal> contribution = contribution(row);
        final Member previous = members.get(key);
        if (previous != null) {
            removeContribution(previous);
            if (!previous.group().equals(newGroup)) {
                emitGroup(previous.group(), out);   // the row left this group
            }
        }
        // A new stamp on EVERY upsert: the input layer promotes a patch to a full-row update, so
        // "last arrived" means most recently updated — even if the patch touched another column.
        final long seq = ++sequence;
        final Map<String, Object> orderValues = orderValues(row);
        addContribution(newGroup, contribution, row, seq, orderValues);
        members.put(key, new Member(newGroup, contribution, seq, orderValues));
        emitGroup(newGroup, out);
    }

    @Override
    protected void onRemove(final RecordKey key, final OperatorSink out) {
        final Member previous = members.remove(key);
        if (previous != null) {
            removeContribution(previous);
            emitGroup(previous.group(), out);
        }
    }

    @Override
    protected void onClear(final OperatorSink out) {
        members.clear();
        groups.clear();
        out.emit(new RecordDelta.Clear());
    }

    private void addContribution(final RecordKey group, final Map<String, BigDecimal> contribution,
            final FieldMap row, final long seq, final Map<String, Object> orderValues) {
        final GroupState state = groups.computeIfAbsent(group, g -> new GroupState(groupValues(row)));
        state.memberCount++;
        contribution.forEach((aggId, value) -> {
            state.sums.merge(aggId, value, BigDecimal::add);
            state.nonNullCounts.merge(aggId, 1L, Long::sum);
        });
        for (final AggregateSpec spec : aggregates) {
            if (!spec.fn().isIndexed() || !orderValues.containsKey(spec.id())) {
                continue;   // an ineligible (null/absent/NaN) ordering value is never filed
            }
            state.indexes.computeIfAbsent(spec.id(), a -> new IndexedState())
                    .put(orderValues.get(spec.id()), seq, row.get(spec.of()));
        }
    }

    private void removeContribution(final Member member) {
        final GroupState state = groups.get(member.group());
        if (state == null) {
            return;
        }
        state.memberCount--;
        member.contribution().forEach((aggId, value) -> {
            state.sums.merge(aggId, value.negate(), BigDecimal::add);
            state.nonNullCounts.merge(aggId, -1L, Long::sum);
        });
        // Retract the index entries under the values this member was FILED under, not the row's
        // current ones — a patch has already overwritten the row by the time we get here.
        member.orderValues().forEach((aggId, orderValue) -> {
            final IndexedState index = state.indexes.get(aggId);
            if (index != null) {
                // No empty-index cleanup: an index lives in GroupState, so it cannot outlive its
                // GROUP (discarded whole below). It can briefly outlive its last ENTRY — a group
                // whose members all have ineligible ordering values — which is bounded by the
                // aggregate count and not worth a branch.
                index.remove(orderValue, member.seq());
            }
        });
        if (state.memberCount == 0) {
            groups.remove(member.group());   // group emptied; discard its (now-irrelevant) running totals
        }
    }

    /** Emit the group's current row, or a Delete if its last member has left. */
    private void emitGroup(final RecordKey group, final OperatorSink out) {
        final GroupState state = groups.get(group);
        if (state == null) {
            out.emit(new RecordDelta.Delete(group));
        } else {
            out.emit(new RecordDelta.Upsert(group, groupRow(state)));
        }
    }

    private FieldMap groupRow(final GroupState state) {
        final FieldMap.Builder row = FieldMap.builder();
        state.groupValues.forEach(row::put);
        for (final AggregateSpec spec : aggregates) {
            switch (spec.fn()) {
                case COUNT -> row.put(spec.id(), state.memberCount);
                case SUM -> row.put(spec.id(),
                        coerce(state.sums.getOrDefault(spec.id(), BigDecimal.ZERO), additiveType(spec)));
                case AVG -> {
                    final long nonNull = state.nonNullCounts.getOrDefault(spec.id(), 0L);
                    if (nonNull > 0) {   // an all-null average is undefined; omit the column
                        // A non-null count is only ever merged beside a sum (addContribution).
                        final BigDecimal sum = Objects.requireNonNull(state.sums.get(spec.id()),
                                "an aggregate with a non-null count has a sum");
                        row.put(spec.id(), average(sum, nonNull, additiveType(spec)));
                    }
                }
                case LAST, MIN, MAX -> {
                    final IndexedState index = state.indexes.get(spec.id());
                    final Map.Entry<OrderKey, @Nullable Object> winner =
                            index == null ? null : index.winner(spec.fn());
                    // No eligible member ⇒ no value for this group (the all-null AVG rule); an
                    // eligible winner whose own `of` is null likewise omits the column — the most
                    // recent row is the answer even when that answer is "no value".
                    if (winner != null && winner.getValue() != null) {
                        row.put(spec.id(), winner.getValue());
                    }
                }
                default -> throw new IllegalStateException("unsupported aggregate fn: " + spec.fn());
            }
        }
        return row.build();
    }

    /**
     * The ordering value each indexed aggregate would file this row under — absent from the map when
     * the row is not a candidate (a NON-VALUE ordering key: null, absent, or NaN). LAST with no
     * {@code by} orders by arrival alone, so it files every row under a constant.
     */
    private Map<String, Object> orderValues(final FieldMap row) {
        final Map<String, Object> values = new LinkedHashMap<>();
        for (final AggregateSpec spec : aggregates) {
            if (!spec.fn().isIndexed()) {
                continue;
            }
            checkCarrier(spec, row.get(spec.of()));
            final String orderColumn = spec.orderColumn();
            if (orderColumn == null) {
                values.put(spec.id(), ARRIVAL_ORDER);   // the seq stamp alone decides
                continue;
            }
            final Object orderValue = row.get(orderColumn);
            if (orderValue != null && !FieldValues.isNonValue(orderValue)) {
                values.put(spec.id(), orderValue);
            }
        }
        return values;
    }

    /**
     * Pass-through emits the row's own value, so nothing converts and nothing would otherwise catch
     * a carrier that disagrees with the column's declared type — which would put (say) a String
     * under a declared FLOAT64 column on the wire. Checked on the ROW path (before any state
     * mutation), so a bad row fails where it arrives rather than later, when it happens to win, and
     * without leaving itself filed in the index (#135).
     */
    private static void checkCarrier(final AggregateSpec spec, final @Nullable Object value) {
        if (value != null && !carrierMatches(Objects.requireNonNull(spec.valueType(),
                "AggregateSpec requires a valueType of an indexed aggregate"), value)) {
            throw new IllegalArgumentException("aggregate '" + spec.id() + "' (" + spec.fn()
                    + ") read a " + value.getClass().getSimpleName() + " from column '" + spec.of()
                    + "', which is declared " + spec.valueType());
        }
    }

    /** The carrier each declared {@link FieldType} is allowed to appear as on the row path. */
    private static boolean carrierMatches(final FieldType type, final Object value) {
        return switch (type) {
            case STRING, ENUM -> value instanceof String;
            case INT64, TIMESTAMP -> value instanceof Long;
            case FLOAT64 -> value instanceof Double;
            case DECIMAL -> value instanceof BigDecimal;
            case BOOL -> value instanceof Boolean;
            case BYTES -> value instanceof byte[];
        };
    }

    /** A row's contribution: one entry per SUM/AVG aggregate whose input value is non-null. */
    private Map<String, BigDecimal> contribution(final FieldMap row) {
        final Map<String, BigDecimal> contribution = new LinkedHashMap<>();
        for (final AggregateSpec spec : aggregates) {
            if (spec.fn() == AggregateFn.COUNT || spec.fn().isIndexed()) {
                continue;   // count is membership; indexed fns pass a value through, they don't total
            }
            final Object value = row.get(spec.of());
            if (value != null) {
                contribution.put(spec.id(), toBigDecimal(value));
            }
        }
        return contribution;
    }

    /** The output type of a SUM/AVG, which {@link AggregateSpec} requires of an additive function. */
    private static AggregateType additiveType(final AggregateSpec spec) {
        return Objects.requireNonNull(spec.type(), "AggregateSpec requires a type of an additive aggregate");
    }

    private static Object coerce(final BigDecimal value, final AggregateType type) {
        return switch (type) {
            case LONG -> value.longValueExact();     // exact: overflow / a fractional sum fails loudly
            case DOUBLE -> value.doubleValue();
            case DECIMAL -> value;
        };
    }

    private static Object average(final BigDecimal sum, final long nonNullCount, final AggregateType type) {
        final BigDecimal divisor = BigDecimal.valueOf(nonNullCount);
        return switch (type) {
            case LONG -> sum.divide(divisor, 0, RoundingMode.HALF_UP).longValueExact();
            case DOUBLE -> sum.divide(divisor, MathContext.DECIMAL64).doubleValue();
            case DECIMAL -> sum.divide(divisor, MathContext.DECIMAL64);
        };
    }

    private RecordKey groupKey(final FieldMap row) {
        final List<Object> values = new ArrayList<>(groupBy.size());
        for (final String column : groupBy) {
            values.add(row.get(column));
        }
        return Keys.composite(values);   // self-delimiting ⇒ injective across distinct group tuples
    }

    private Map<String, Object> groupValues(final FieldMap row) {
        final Map<String, Object> values = new LinkedHashMap<>();
        for (final String column : groupBy) {
            final Object value = row.get(column);
            if (value != null) {
                values.put(column, value);
            }
        }
        return values;
    }

    private static BigDecimal toBigDecimal(final Object value) {
        return switch (value) {
            case BigDecimal decimal -> decimal;
            case Long l -> BigDecimal.valueOf(l);
            case Double d -> BigDecimal.valueOf(d);
            default -> throw new IllegalArgumentException(
                    "cannot aggregate non-numeric value of type " + value.getClass().getSimpleName());
        };
    }

    /** A group's running state: group-by column values, per-aggregate running sums + non-null counts, members. */
    private static final class GroupState {

        private final Map<String, Object> groupValues;
        private final Map<String, BigDecimal> sums = new LinkedHashMap<>();
        private final Map<String, Long> nonNullCounts = new LinkedHashMap<>();
        // Per indexed aggregate; lives HERE so it is discarded with the group and can never strand.
        private final Map<String, IndexedState> indexes = new LinkedHashMap<>();
        private long memberCount;

        private GroupState(final Map<String, Object> values) {
            this.groupValues = values;
        }
    }

    /**
     * An input row's current group, its per-aggregate (non-null) contribution for exact subtraction,
     * its arrival sequence stamp, and the ordering value each indexed aggregate filed it under —
     * the last because {@code SingleInputOperator} merges a patch into the row BEFORE this operator
     * sees it, so the pre-patch ordering value could not otherwise be retracted (#135).
     */
    private record Member(RecordKey group, Map<String, BigDecimal> contribution, long seq,
            Map<String, Object> orderValues) {
    }

    /**
     * One indexed aggregate's per-group index: members ordered by their ordering value (ties, and
     * the arrival-ordered case, broken by sequence stamp). Non-values (null/absent/NaN) are never
     * filed, so the winner can never be one.
     */
    private static final class IndexedState {

        // A winner's own `of` may be absent, so an emitted value may be null (see the LAST/MIN/MAX case).
        private final NavigableMap<OrderKey, @Nullable Object> byOrder = new TreeMap<>();

        private void put(final Object orderValue, final long seq, final @Nullable Object emitted) {
            byOrder.put(new OrderKey(orderValue, seq), emitted);
        }

        private void remove(final Object orderValue, final long seq) {
            byOrder.remove(new OrderKey(orderValue, seq));
        }

        /** LAST/MAX take the greatest ordering value; MIN the least. */
        private Map.@Nullable Entry<OrderKey, @Nullable Object> winner(final AggregateFn fn) {
            return fn == AggregateFn.MIN ? byOrder.firstEntry() : byOrder.lastEntry();
        }
    }

    /** An index entry's sort key: the ordering value, then the arrival stamp as a total-order tiebreak. */
    private record OrderKey(Object value, long seq) implements Comparable<OrderKey> {

        @Override
        public int compareTo(final OrderKey other) {
            final int byValue = FieldValues.compare(value, other.value);
            return byValue != 0 ? byValue : Long.compare(seq, other.seq);
        }
    }
}
