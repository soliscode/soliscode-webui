package com.soliscode.webui.view.vtable;

import java.util.Objects;

/**
 * One output column of an {@link AggregateOperator}: the aggregate function, the input column it reads
 * (for column aggregates), and the declared output carrier type (doc 07 §Data sources —
 * {@code aggregates: [{id, fn, of}]}; the type comes from the virtual table's schema).
 *
 * @param id   the output column id
 * @param fn   the aggregate function
 * @param of   the input column to aggregate; ignored (may be blank) for {@link AggregateFn#COUNT}
 * @param type the output carrier type ({@link AggregateFn#COUNT} is always {@link AggregateType#LONG})
 */
public record AggregateSpec(String id, AggregateFn fn, String of, AggregateType type) {

    public AggregateSpec {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(fn, "fn");
        Objects.requireNonNull(type, "type");
        if (id.isBlank()) {
            throw new IllegalArgumentException("aggregate id must not be blank");
        }
        if (fn != AggregateFn.COUNT && (of == null || of.isBlank())) {
            throw new IllegalArgumentException("aggregate '" + id + "' (" + fn + ") needs an 'of' column");
        }
    }

    /** A COUNT aggregate (no input column; counts rows in the group, always a LONG). */
    public static AggregateSpec count(final String id) {
        return new AggregateSpec(id, AggregateFn.COUNT, "", AggregateType.LONG);
    }

    /** A column aggregate (SUM/AVG) over {@code of} with the declared output type. */
    public static AggregateSpec of(final String id, final AggregateFn fn, final String of,
            final AggregateType type) {
        return new AggregateSpec(id, fn, of, type);
    }
}
