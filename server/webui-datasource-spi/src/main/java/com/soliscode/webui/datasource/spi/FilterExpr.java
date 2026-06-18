package com.soliscode.webui.datasource.spi;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A typed predicate over a row, used to push a snapshot filter down to a source (plugin-spi.md). A small
 * sealed AST — {@link Compare} leaves combined by {@link And}/{@link Or} — rather than an expression
 * string, so a plugin can translate it (SQL {@code WHERE}, a REST query param) or evaluate it locally via
 * {@link #evaluate(FieldMap)} when it cannot push down. Filtering is semantic and applies <em>before</em>
 * a snapshot's {@code maxRows} cap, so a plugin must never return a non-matching row.
 *
 * <p>The host normalizes each {@link Compare} literal to the column's declared carrier type before
 * evaluation, so equality and the ordered operators see type-aligned operands. Following SQL three-valued
 * logic, a comparison with a null operand (an absent column, or a null literal) is unknown and matches
 * nothing — there is no {@code IS NULL} form in this MVP filter.
 */
public sealed interface FilterExpr permits FilterExpr.Compare, FilterExpr.And, FilterExpr.Or {

    /** Evaluate this predicate against {@code row}; a null operand (absent column or null literal) is false. */
    boolean evaluate(FieldMap row);

    /** Comparison operators. */
    enum Op { EQ, NE, LT, LTE, GT, GTE }

    /** {@code column op literal} — the literal's type should match the column's declared type. */
    record Compare(String column, Op op, Object literal) implements FilterExpr {
        public Compare {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(op, "op");
            if (column.isBlank()) {
                throw new IllegalArgumentException("column must not be blank");
            }
        }

        @Override
        public boolean evaluate(final FieldMap row) {
            final Object value = row.get(column);
            if (value == null || literal == null) {
                return false;   // SQL three-valued logic: a null operand is unknown ⇒ matches nothing
            }
            return switch (op) {
                case EQ -> valueEquals(value, literal);
                case NE -> !valueEquals(value, literal);
                case LT -> compare(value, literal) < 0;
                case LTE -> compare(value, literal) <= 0;
                case GT -> compare(value, literal) > 0;
                case GTE -> compare(value, literal) >= 0;
            };
        }

        private static boolean valueEquals(final Object value, final Object literal) {
            if (value instanceof final byte[] left && literal instanceof final byte[] right) {
                return Arrays.equals(left, right);
            }
            return value.equals(literal);
        }
    }

    /** Conjunction — true iff every term is true (an empty conjunction is true). */
    record And(List<FilterExpr> terms) implements FilterExpr {
        public And {
            terms = List.copyOf(Objects.requireNonNull(terms, "terms"));
        }

        @Override
        public boolean evaluate(final FieldMap row) {
            return terms.stream().allMatch(term -> term.evaluate(row));
        }
    }

    /** Disjunction — true iff any term is true (an empty disjunction is false). */
    record Or(List<FilterExpr> terms) implements FilterExpr {
        public Or {
            terms = List.copyOf(Objects.requireNonNull(terms, "terms"));
        }

        @Override
        public boolean evaluate(final FieldMap row) {
            return terms.stream().anyMatch(term -> term.evaluate(row));
        }
    }

    private static int compare(final Object value, final Object literal) {
        if (value instanceof final String left && literal instanceof final String right) {
            return left.compareTo(right);
        }
        return toDecimal(value).compareTo(toDecimal(literal));
    }

    private static BigDecimal toDecimal(final Object value) {
        return switch (value) {
            case Long l -> BigDecimal.valueOf(l);
            case Integer i -> BigDecimal.valueOf(i);
            case Double d -> BigDecimal.valueOf(d);
            case BigDecimal bd -> bd;
            default -> throw new IllegalArgumentException("value is not orderable as a number: " + value);
        };
    }
}
