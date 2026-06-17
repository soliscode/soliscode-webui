package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Group-by aggregate operator (doc 06 §Virtual table model) for the additive functions
 * (sum / count / avg), maintained incrementally from per-group running totals + a member count — no
 * per-value index. The output table is keyed by the {@code groupBy} columns; each output row carries the
 * group's column values plus one column per {@link AggregateSpec}.
 *
 * <p>Each input row contributes to exactly one group (derived from its {@code groupBy} values). When a
 * row changes, its old contribution is subtracted from its previous group and its new contribution added
 * to its current group; a group whose last member leaves is emitted as a {@code Delete}. So a single
 * input update can emit two group rows (the row migrating between groups). Extends
 * {@link SingleInputOperator} for the full-row input materialization; emits group-keyed deltas.
 */
public final class AggregateOperator extends SingleInputOperator {

    /** Joins group-by values into a stable key; the separator is a control char unlikely in values. */
    private static final String GROUP_SEPARATOR = "\u0001";

    private final List<String> groupBy;
    private final List<AggregateSpec> aggregates;

    private final Map<RecordKey, Member> members = new LinkedHashMap<>();
    private final Map<RecordKey, GroupState> groups = new LinkedHashMap<>();
    /** Output carrier type per SUM aggregate, learned from the first value (so a long sum stays a long). */
    private final Map<String, Class<?>> sumCarriers = new LinkedHashMap<>();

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
            if (!previous.group.equals(newGroup)) {
                emitGroup(previous.group, out);   // the row left this group
            }
        }
        addContribution(newGroup, contribution, row);
        members.put(key, new Member(newGroup, contribution));
        emitGroup(newGroup, out);
    }

    @Override
    protected void onRemove(final RecordKey key, final OperatorSink out) {
        final Member previous = members.remove(key);
        if (previous != null) {
            removeContribution(previous);
            emitGroup(previous.group, out);
        }
    }

    @Override
    protected void onClear(final OperatorSink out) {
        members.clear();
        groups.clear();
        out.emit(new RecordDelta.Clear());
    }

    private void addContribution(final RecordKey group, final Map<String, BigDecimal> contribution,
            final FieldMap row) {
        final GroupState state = groups.computeIfAbsent(group, g -> new GroupState(groupValues(row)));
        state.count++;
        for (final Map.Entry<String, BigDecimal> entry : contribution.entrySet()) {
            state.sums.merge(entry.getKey(), entry.getValue(), BigDecimal::add);
        }
    }

    private void removeContribution(final Member member) {
        final GroupState state = groups.get(member.group);
        if (state == null) {
            return;
        }
        state.count--;
        for (final Map.Entry<String, BigDecimal> entry : member.contribution.entrySet()) {
            state.sums.merge(entry.getKey(), entry.getValue().negate(), BigDecimal::add);
        }
        if (state.count == 0) {
            groups.remove(member.group);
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
                case COUNT -> row.put(spec.id(), state.count);
                case SUM -> row.put(spec.id(), coerceSum(spec.id(), state.sums.getOrDefault(spec.id(),
                        BigDecimal.ZERO)));
                case AVG -> row.put(spec.id(),
                        state.sums.getOrDefault(spec.id(), BigDecimal.ZERO).doubleValue() / state.count);
                default -> throw new IllegalStateException("unsupported aggregate fn: " + spec.fn());
            }
        }
        return row.build();
    }

    private Map<String, BigDecimal> contribution(final FieldMap row) {
        final Map<String, BigDecimal> contribution = new LinkedHashMap<>();
        for (final AggregateSpec spec : aggregates) {
            if (spec.fn() == AggregateFn.COUNT) {
                continue;   // count is membership, not a column total
            }
            final Object value = row.get(spec.of());
            if (spec.fn() == AggregateFn.SUM && value != null) {
                sumCarriers.putIfAbsent(spec.id(), value.getClass());
            }
            contribution.put(spec.id(), toBigDecimal(value));
        }
        return contribution;
    }

    private Object coerceSum(final String aggId, final BigDecimal sum) {
        final Class<?> carrier = sumCarriers.get(aggId);
        if (carrier == Long.class || carrier == Integer.class) {
            return sum.longValue();
        }
        if (carrier == Double.class) {
            return sum.doubleValue();
        }
        return sum;   // decimal (or never-seen: a zero BigDecimal)
    }

    private RecordKey groupKey(final FieldMap row) {
        final StringBuilder key = new StringBuilder();
        for (final String column : groupBy) {
            key.append(column).append('=').append(row.get(column)).append(GROUP_SEPARATOR);
        }
        return RecordKey.of(key.toString());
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
            case null -> BigDecimal.ZERO;
            case BigDecimal decimal -> decimal;
            case Long l -> BigDecimal.valueOf(l);
            case Integer i -> BigDecimal.valueOf(i);
            case Double d -> BigDecimal.valueOf(d);
            default -> throw new IllegalArgumentException(
                    "cannot aggregate non-numeric value of type " + value.getClass().getSimpleName());
        };
    }

    /** A group's running state: the group-by column values, per-aggregate running sums, and member count. */
    private static final class GroupState {

        private final Map<String, Object> groupValues;
        private final Map<String, BigDecimal> sums = new LinkedHashMap<>();
        private long count;

        private GroupState(final Map<String, Object> values) {
            this.groupValues = values;
        }
    }

    /** An input row's current group and its per-aggregate contribution, so it can be subtracted on change. */
    private record Member(RecordKey group, Map<String, BigDecimal> contribution) {
    }
}
