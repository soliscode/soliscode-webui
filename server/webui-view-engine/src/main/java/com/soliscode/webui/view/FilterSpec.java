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
 */
public record FilterSpec(List<Clause> clauses, List<Clause> anyOf) {

    public FilterSpec {
        clauses = List.copyOf(clauses);
        anyOf = List.copyOf(anyOf);
    }

    /** A filter with only AND clauses and no OR (search) group. */
    public FilterSpec(final List<Clause> andClauses) {
        this(andClauses, List.of());
    }

    /** An empty filter (admits every row). */
    public static FilterSpec none() {
        return new FilterSpec(List.of(), List.of());
    }

    /** One column predicate: {@code column op value(s)}. Scalar ops take one value; {@code IN} takes ≥1. */
    public record Clause(String column, Op op, List<String> values) {
        public Clause {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(op, "op");
            values = List.copyOf(values);
        }
    }

    /** The comparison operators a clause may use; {@link RowFilters} enforces which apply to each type. */
    public enum Op {
        EQ,
        NEQ,
        CONTAINS,
        LT,
        LTE,
        GT,
        GTE,
        IN
    }
}
