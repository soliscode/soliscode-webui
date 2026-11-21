/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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

    /**
     * Evaluate this predicate against {@code row}; a null operand (absent column or null literal) is false.
     *
     * @param row the row to test, keyed by column id
     * @return whether {@code row} matches
     * @throws IllegalArgumentException if an ordered operator ({@code LT}, {@code LTE}, {@code GT},
     *                                  {@code GTE}) meets operands that are not both strings or both numbers
     *                                  ({@code Long}, {@code Integer}, {@code Double}, {@code BigDecimal}), or
     *                                  a {@code Double} operand that is NaN or infinite (a
     *                                  {@link NumberFormatException} from {@code BigDecimal.valueOf})
     */
    boolean evaluate(FieldMap row);

    /** Comparison operators. */
    enum Op {
        /** Equal. */
        EQ,
        /** Not equal. */
        NE,
        /** Less than. */
        LT,
        /** Less than or equal. */
        LTE,
        /** Greater than. */
        GT,
        /** Greater than or equal. */
        GTE
    }

    /**
     * {@code column op literal} — the literal's type should match the column's declared type.
     *
     * <p>{@code EQ} and {@code NE} compare with {@code equals} ({@code byte[]} by content). The ordered
     * operators compare two strings lexicographically, and otherwise compare numerically, accepting
     * {@code Long}, {@code Integer}, {@code Double} and {@code BigDecimal}.
     *
     * @param column  the id of the column whose value is compared
     * @param op      the comparison
     * @param literal the value to compare against; {@code null} makes the comparison match nothing
     */
    record Compare(String column, Op op, Object literal) implements FilterExpr {
        /**
         * Validates the comparison.
         *
         * @throws NullPointerException     if {@code column} or {@code op} is null
         * @throws IllegalArgumentException if {@code column} is blank
         */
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

    /**
     * Conjunction — true iff every term is true (an empty conjunction is true).
     *
     * @param terms the predicates that must all match
     */
    record And(List<FilterExpr> terms) implements FilterExpr {
        /**
         * Takes an unmodifiable copy of {@code terms}.
         *
         * @throws NullPointerException if {@code terms} or any term is null
         */
        public And {
            terms = List.copyOf(Objects.requireNonNull(terms, "terms"));
        }

        @Override
        public boolean evaluate(final FieldMap row) {
            return terms.stream().allMatch(term -> term.evaluate(row));
        }
    }

    /**
     * Disjunction — true iff any term is true (an empty disjunction is false).
     *
     * @param terms the predicates of which at least one must match
     */
    record Or(List<FilterExpr> terms) implements FilterExpr {
        /**
         * Takes an unmodifiable copy of {@code terms}.
         *
         * @throws NullPointerException if {@code terms} or any term is null
         */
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
