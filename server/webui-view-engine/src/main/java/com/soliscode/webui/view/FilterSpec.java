/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.List;
import java.util.Objects;

/**
 * A structured user filter (tables.md T8/T9): a conjunction (AND) of per-column {@link #clauses} (the
 * grid's per-column controls), optionally intersected with an OR group {@link #anyOf} (full-text search
 * across searchable columns — a row matches when ANY anyOf clause matches). Membership is
 * {@code (clauses AND-ed) AND (anyOf OR-ed, when present)}. It is the safe alternative to a free-form
 * expression language for client input — {@link RowFilters#compile} turns it into a typed
 * {@link RowFilter} validated against the table schema, so there is no expression parsing/escaping/eval
 * on the row path (cf. the CEL used for trusted virtual-table metadata). The wire carrier is the
 * {@code Subscribe.filter} string (JSON); that JSON ⇄ {@code FilterSpec} mapping lives at the transport
 * boundary, not here.
 *
 * <p>Each {@link Clause} holds its values as strings; the compiler parses them to the column's carrier
 * type (e.g. {@link java.math.BigDecimal} for a decimal column) so exactness is preserved.
 *
 * @param clauses the per-column clauses, all of which must hold; copied, so the list is immutable
 * @param anyOf the OR group, of which at least one must hold when it is non-empty; copied
 */
public record FilterSpec(List<Clause> clauses, List<Clause> anyOf) {

    /**
     * Copies both lists into immutable lists.
     *
     * @param clauses the AND clauses; must not be {@code null} nor contain {@code null}
     * @param anyOf the OR clauses; must not be {@code null} nor contain {@code null}
     */
    public FilterSpec {
        clauses = List.copyOf(clauses);
        anyOf = List.copyOf(anyOf);
    }

    /**
     * A filter with only AND clauses and no OR (search) group.
     *
     * @param andClauses the per-column clauses, all of which must hold
     */
    public FilterSpec(final List<Clause> andClauses) {
        this(andClauses, List.of());
    }

    /**
     * An empty filter (admits every row).
     *
     * @return a filter with no clauses in either group
     */
    public static FilterSpec none() {
        return new FilterSpec(List.of(), List.of());
    }

    /**
     * One column predicate: {@code column op value(s)}. Scalar ops take one value; {@code IN} takes ≥1.
     *
     * @param column the id of the column the clause tests
     * @param op the comparison
     * @param values the operand(s) as strings, parsed by {@link RowFilters#compile} to the column's carrier
     */
    public record Clause(String column, Op op, List<String> values) {
        /**
         * Rejects a {@code null} column or operator and copies {@code values} into an immutable list.
         *
         * @param column the id of the column the clause tests
         * @param op the comparison
         * @param values the operand(s); must not be {@code null} nor contain {@code null}
         * @throws NullPointerException if {@code column}, {@code op} or {@code values} is {@code null}
         */
        public Clause {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(op, "op");
            values = List.copyOf(values);
        }
    }

    /** The comparison operators a clause may use; {@link RowFilters} enforces which apply to each type. */
    public enum Op {
        /** Equal to the value. */
        EQ,
        /** Present and not equal to the value; a row missing the column fails it. */
        NEQ,
        /** Contains the value as a substring (text columns only). */
        CONTAINS,
        /** Less than the value (numeric and timestamp columns only). */
        LT,
        /** Less than or equal to the value (numeric and timestamp columns only). */
        LTE,
        /** Greater than the value (numeric and timestamp columns only). */
        GT,
        /** Greater than or equal to the value (numeric and timestamp columns only). */
        GTE,
        /** Equal to any one of the values (not boolean columns). */
        IN
    }
}
