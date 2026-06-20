package com.soliscode.webui.view;

import java.util.List;
import java.util.Objects;

/**
 * A structured user filter (tables.md T8): a conjunction (AND) of per-column clauses, the shape the
 * grid's per-column controls produce. It is the safe alternative to a free-form expression language for
 * client input — {@link RowFilters#compile} turns it into a typed {@link RowFilter} validated against the
 * table schema, so there is no expression parsing/escaping/eval on the row path (cf. the CEL used for
 * trusted virtual-table metadata). The wire carrier is the {@code Subscribe.filter} string (JSON); that
 * JSON ⇄ {@code FilterSpec} mapping lives at the transport boundary, not here.
 *
 * <p>Each {@link Clause} holds its values as strings; the compiler parses them to the column's carrier
 * type (e.g. {@link java.math.BigDecimal} for a decimal column) so exactness is preserved.
 */
public record FilterSpec(List<Clause> clauses) {

    public FilterSpec {
        clauses = List.copyOf(clauses);
    }

    /** An empty filter (admits every row). */
    public static FilterSpec none() {
        return new FilterSpec(List.of());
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
