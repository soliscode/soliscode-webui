/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldType;

/**
 * One output column of an {@link AggregateOperator}: the aggregate function, the input column it reads
 * (for column aggregates), and the declared output carrier type (doc 07 §Data sources —
 * {@code aggregates: [{id, fn, of}]}; the type comes from the virtual table's schema).
 *
 * @param id   the output column id
 * @param fn   the aggregate function
 * @param of   the input column to aggregate; ignored (may be blank) for {@link AggregateFn#COUNT}
 * @param type the output carrier for an ADDITIVE function; {@code null} for an indexed one, which
 *             passes its input value through rather than computing a new number
 * @param by   the ordering column for {@link AggregateFn#LAST} ({@code null} ⇒ order by arrival);
 *             rejected for every other function
 * @param valueType the input column's own type, carried by an INDEXED function because that is the
 *             type its output column publishes; {@code null} for an additive one
 */
public record AggregateSpec(String id, AggregateFn fn, String of, @Nullable AggregateType type,
        @Nullable String by, @Nullable FieldType valueType) {

    /**
     * Validates the components.
     *
     * @throws IllegalArgumentException if {@code id} is blank, a function other than COUNT has no
     *         {@code of} column, or {@code by} is set on a function other than LAST
     * @throws NullPointerException if {@code id} or {@code fn} is null, {@code type} is null for an
     *         additive function, or {@code valueType} is null for an indexed one
     */
    public AggregateSpec {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(fn, "fn");
        if (id.isBlank()) {
            throw new IllegalArgumentException("aggregate id must not be blank");
        }
        if (fn != AggregateFn.COUNT && (of == null || of.isBlank())) {
            throw new IllegalArgumentException("aggregate '" + id + "' (" + fn + ") needs an 'of' column");
        }
        if (fn.isIndexed()) {
            // Pass-through: the output carries the INPUT column's type, so the numeric ladder does
            // not apply and the carrier is checked on the row path instead (#135).
            Objects.requireNonNull(valueType, "valueType (indexed aggregate '" + id + "')");
        } else {
            Objects.requireNonNull(type, "type");
        }
        if (by != null && !by.isBlank() && fn != AggregateFn.LAST) {
            throw new IllegalArgumentException(
                    "aggregate '" + id + "': 'by' is accepted only with 'last', not " + fn);
        }
    }

    /**
     * The ordering column for an INDEXED aggregate: {@code by} for LAST (null ⇒ order by arrival),
     * its own {@code of} for MIN/MAX. Null for an additive function, where ordering has no meaning.
     *
     * @return the column the index orders by, or {@code null} for an additive function or an
     *         arrival-ordered LAST
     */
    public @Nullable String orderColumn() {
        if (!fn.isIndexed()) {
            return null;
        }
        if (fn == AggregateFn.LAST) {
            return by == null || by.isBlank() ? null : by;   // null ⇒ order by arrival
        }
        return of;
    }

    /**
     * A COUNT aggregate (no input column; counts rows in the group, always a LONG).
     *
     * @param id the output column that carries the count
     * @return the COUNT spec
     * @throws IllegalArgumentException if {@code id} is blank
     */
    public static AggregateSpec count(final String id) {
        return new AggregateSpec(id, AggregateFn.COUNT, "", AggregateType.LONG, null, null);
    }

    /**
     * An ADDITIVE column aggregate (SUM/AVG) over {@code of} with the declared numeric output type.
     *
     * @param id   the output column
     * @param fn   the additive function to apply
     * @param of   the input column it totals; the pipeline factory requires it to be numeric
     * @param type the carrier the result is emitted in
     * @return the additive spec
     * @throws IllegalArgumentException if {@code id} is blank, or {@code of} is blank for a function
     *         other than COUNT
     * @throws NullPointerException if {@code fn} is an indexed function, which needs a {@code valueType}
     *         this factory does not take
     */
    public static AggregateSpec of(final String id, final AggregateFn fn, final String of,
            final AggregateType type) {
        return new AggregateSpec(id, fn, of, type, null, null);
    }

    /**
     * An INDEXED aggregate (LAST/MIN/MAX): emits {@code of}'s value unchanged, so the output column
     * carries {@code valueType} — the input column's own type. {@code by} orders a LAST (null ⇒ by
     * arrival) and must be null for MIN/MAX, which order by {@code of}.
     *
     * @param id        the output column
     * @param fn        the indexed function (LAST, MIN or MAX)
     * @param of        the input column whose value is emitted
     * @param by        the column a LAST orders by; {@code null} or blank orders by arrival
     * @param valueType the declared type of {@code of}, which the output column publishes
     * @return the indexed spec
     * @throws IllegalArgumentException if {@code id} is blank, {@code of} is blank for a function other
     *         than COUNT, or {@code by} is set for a function other than LAST
     * @throws NullPointerException if {@code valueType} is null, or {@code fn} is an additive function,
     *         which needs a {@code type} this factory does not take
     */
    public static AggregateSpec indexed(final String id, final AggregateFn fn, final String of,
            final @Nullable String by, final FieldType valueType) {
        return new AggregateSpec(id, fn, of, null, by, valueType);
    }
}
