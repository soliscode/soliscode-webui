package com.soliscode.webui.view.vtable;

import java.util.Objects;

/**
 * One output column of an {@link AggregateOperator}: the aggregate function and (for column aggregates)
 * the input column it reads (doc 07 §Data sources — {@code aggregates: [{id, fn, of}]}).
 *
 * @param id the output column id
 * @param fn the aggregate function
 * @param of the input column to aggregate; ignored (may be blank) for {@link AggregateFn#COUNT}
 */
public record AggregateSpec(String id, AggregateFn fn, String of) {

    public AggregateSpec {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(fn, "fn");
        if (id.isBlank()) {
            throw new IllegalArgumentException("aggregate id must not be blank");
        }
        if (fn != AggregateFn.COUNT && (of == null || of.isBlank())) {
            throw new IllegalArgumentException("aggregate '" + id + "' (" + fn + ") needs an 'of' column");
        }
    }

    /** A COUNT aggregate (no input column). */
    public static AggregateSpec count(final String id) {
        return new AggregateSpec(id, AggregateFn.COUNT, "");
    }

    /** A column aggregate (SUM/AVG) over {@code of}. */
    public static AggregateSpec of(final String id, final AggregateFn fn, final String of) {
        return new AggregateSpec(id, fn, of);
    }
}
