package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Group-by aggregate operator (doc 06 §Virtual table model) for the additive functions
 * (sum / count / avg), maintained incrementally from per-group running totals + counts — no per-value
 * index. The output table is keyed by the {@code groupBy} columns; each output row carries the group's
 * column values plus one column per {@link AggregateSpec}.
 *
 * <p>Each input row contributes to exactly one group (derived from its {@code groupBy} values). When a
 * row changes, its old contribution is subtracted from its previous group and its new contribution added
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

    private final List<String> groupBy;
    private final List<AggregateSpec> aggregates;

    private final Map<RecordKey, Member> members = new LinkedHashMap<>();
    private final Map<RecordKey, GroupState> groups = new LinkedHashMap<>();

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
        addContribution(newGroup, contribution, row);
        members.put(key, new Member(newGroup, contribution));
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
            final FieldMap row) {
        final GroupState state = groups.computeIfAbsent(group, g -> new GroupState(groupValues(row)));
        state.memberCount++;
        contribution.forEach((aggId, value) -> {
            state.sums.merge(aggId, value, BigDecimal::add);
            state.nonNullCounts.merge(aggId, 1L, Long::sum);
        });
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
                        coerce(state.sums.getOrDefault(spec.id(), BigDecimal.ZERO), spec.type()));
                case AVG -> {
                    final long nonNull = state.nonNullCounts.getOrDefault(spec.id(), 0L);
                    if (nonNull > 0) {   // an all-null average is undefined; omit the column
                        row.put(spec.id(), average(state.sums.get(spec.id()), nonNull, spec.type()));
                    }
                }
                default -> throw new IllegalStateException("unsupported aggregate fn: " + spec.fn());
            }
        }
        return row.build();
    }

    /** A row's contribution: one entry per SUM/AVG aggregate whose input value is non-null. */
    private Map<String, BigDecimal> contribution(final FieldMap row) {
        final Map<String, BigDecimal> contribution = new LinkedHashMap<>();
        for (final AggregateSpec spec : aggregates) {
            if (spec.fn() == AggregateFn.COUNT) {
                continue;   // count is membership, not a column total
            }
            final Object value = row.get(spec.of());
            if (value != null) {
                contribution.put(spec.id(), toBigDecimal(value));
            }
        }
        return contribution;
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
        final StringBuilder key = new StringBuilder();
        for (final String column : groupBy) {
            key.append(encode(row.get(column)));   // self-delimiting per value ⇒ injective in fixed order
        }
        return RecordKey.of(key.toString());
    }

    /** A self-delimiting, type-tagged encoding so distinct group-value tuples never collide. */
    private static String encode(final Object value) {
        return switch (value) {
            case null -> "0;";
            case String s -> "s" + s.length() + ':' + s;      // length-prefixed ⇒ delimiter-safe
            case Long l -> "l" + l + ';';
            case Boolean b -> "z" + b + ';';
            case Double d -> "d" + Double.doubleToLongBits(d) + ';';
            case BigDecimal m -> "m" + m.stripTrailingZeros().toPlainString() + ';';
            case byte[] bytes -> "b" + HexFormat.of().formatHex(bytes) + ';';
            default -> "x" + value.getClass().getName() + ':' + value + ';';
        };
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
        private long memberCount;

        private GroupState(final Map<String, Object> values) {
            this.groupValues = values;
        }
    }

    /** An input row's current group and its per-aggregate (non-null) contribution, for exact subtraction. */
    private record Member(RecordKey group, Map<String, BigDecimal> contribution) {
    }
}
