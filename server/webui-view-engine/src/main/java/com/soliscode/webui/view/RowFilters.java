/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntPredicate;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.view.FilterSpec.Clause;
import com.soliscode.webui.view.FilterSpec.Op;

/**
 * Compiles a structured {@link FilterSpec} into a typed {@link RowFilter} validated against a table
 * schema (tables.md T8). Each clause becomes a per-column predicate over the value's canonical carrier
 * (a {@link BigDecimal} for a decimal column, {@code Long} epoch-micros for a timestamp, …) so compares
 * are exact — no expression parsing or evaluation runs on the row path. The clauses are ANDed.
 *
 * <p>Validation is fail-closed for the client: an unknown column, an operator that doesn't apply to the
 * column type, an unparseable value, or a cap exceeded throws {@link FilterCompileException} (→
 * {@code SUBSCRIBE_REJECT {INVALID_FILTER}}). At evaluation time a row missing the column fails the
 * clause (excluded) rather than being treated as a zero/empty default.
 */
public final class RowFilters {

    /** Max clauses in one filter (a per-column UI can't realistically exceed this). */
    static final int MAX_CLAUSES = 64;
    /** Max values in a single {@code IN} clause. */
    static final int MAX_IN_VALUES = 256;
    /** Max characters in a single clause value. */
    static final int MAX_VALUE_LENGTH = 1024;

    private RowFilters() {
    }

    /**
     * Compiles {@code spec} against {@code schema} (column id → type); an empty spec admits all rows.
     *
     * @param spec the structured filter from the client
     * @param schema the table's column types, keyed by column id
     * @return a predicate that holds when every {@code clauses} entry holds and, if {@code anyOf} is non-empty,
     *         at least one of its entries holds
     * @throws FilterCompileException if the spec exceeds the clause cap, names an unknown or bytes column,
     *         applies an operator the column type does not support, gives a clause no value, more than one value
     *         for a non-{@code IN} operator or too many {@code IN} values, or has a value that is too long,
     *         unparseable for the column type, or a non-finite number
     * @throws NullPointerException if {@code spec} or {@code schema} is {@code null}
     */
    public static RowFilter compile(final FilterSpec spec, final Map<String, FieldType> schema) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(schema, "schema");
        final List<Clause> clauses = spec.clauses();
        final List<Clause> anyOf = spec.anyOf();
        if (clauses.size() + anyOf.size() > MAX_CLAUSES) {
            throw new FilterCompileException("too many filter clauses: " + (clauses.size() + anyOf.size())
                    + " (max " + MAX_CLAUSES + ")");
        }
        final List<RowFilter> andPredicates = compileEach(clauses, schema);
        final List<RowFilter> orPredicates = compileEach(anyOf, schema);
        if (andPredicates.isEmpty() && orPredicates.isEmpty()) {
            return RowFilter.all();
        }
        return (key, row) -> {
            for (final RowFilter predicate : andPredicates) {
                if (!predicate.test(key, row)) {
                    return false; // every AND clause must hold
                }
            }
            if (orPredicates.isEmpty()) {
                return true;
            }
            for (final RowFilter predicate : orPredicates) {
                if (predicate.test(key, row)) {
                    return true; // any OR clause suffices
                }
            }
            return false;
        };
    }

    private static List<RowFilter> compileEach(final List<Clause> clauses, final Map<String, FieldType> schema) {
        final List<RowFilter> predicates = new ArrayList<>(clauses.size());
        for (final Clause clause : clauses) {
            predicates.add(clausePredicate(clause, schema));
        }
        return predicates;
    }

    private static RowFilter clausePredicate(final Clause clause, final Map<String, FieldType> schema) {
        final String column = clause.column();
        final FieldType type = schema.get(column);
        if (type == null) {
            throw new FilterCompileException("unknown filter column: " + column);
        }
        final Op op = clause.op();
        final List<String> values = clause.values();
        validateArity(column, op, values);
        return switch (type) {
            case STRING, ENUM -> textClause(column, op, values);
            case INT64, TIMESTAMP -> comparableClause(column, op, values, RowFilters::asLong, RowFilters::parseLong);
            case FLOAT64 -> comparableClause(column, op, values, RowFilters::asDouble, RowFilters::parseDouble);
            case DECIMAL -> comparableClause(column, op, values, RowFilters::asDecimal, RowFilters::parseDecimal);
            case BOOL -> boolClause(column, op, values);
            case BYTES -> throw new FilterCompileException("filter not supported on a bytes column: " + column);
        };
    }

    private static void validateArity(final String column, final Op op, final List<String> values) {
        if (values.isEmpty()) {
            throw new FilterCompileException("filter clause requires a value: " + column);
        }
        for (final String value : values) {
            if (value.length() > MAX_VALUE_LENGTH) {
                throw new FilterCompileException("filter value too long for column: " + column);
            }
        }
        if (op == Op.IN) {
            if (values.size() > MAX_IN_VALUES) {
                throw new FilterCompileException(
                        "too many IN values for column: " + column + " (max " + MAX_IN_VALUES + ")");
            }
        } else if (values.size() != 1) {
            throw new FilterCompileException("operator " + op + " takes exactly one value: " + column);
        }
    }

    private static RowFilter textClause(final String column, final Op op, final List<String> values) {
        return switch (op) {
            case CONTAINS -> {
                final String needle = values.get(0);
                yield (key, row) -> {
                    final String value = asString(row, column);
                    return value != null && value.contains(needle);
                };
            }
            case EQ -> {
                final String target = values.get(0);
                yield (key, row) -> target.equals(asString(row, column));
            }
            case NEQ -> {
                final String target = values.get(0);
                yield (key, row) -> {
                    final String value = asString(row, column);
                    return value != null && !value.equals(target);
                };
            }
            case IN -> {
                final Set<String> allowed = Set.copyOf(values);
                yield (key, row) -> {
                    final String value = asString(row, column);
                    return value != null && allowed.contains(value);
                };
            }
            default -> throw new FilterCompileException(
                    "operator " + op + " is not valid for a text column: " + column);
        };
    }

    private static RowFilter boolClause(final String column, final Op op, final List<String> values) {
        final boolean target = parseBool(values.get(0));
        return switch (op) {
            case EQ -> (key, row) -> {
                final Boolean value = asBool(row, column);
                return value != null && value == target;
            };
            case NEQ -> (key, row) -> {
                final Boolean value = asBool(row, column);
                return value != null && value != target;
            };
            default -> throw new FilterCompileException(
                    "operator " + op + " is not valid for a boolean column: " + column);
        };
    }

    private static <T extends Comparable<T>> RowFilter comparableClause(final String column, final Op op,
            final List<String> values, final BiFunction<FieldMap, String, T> extract, final Function<String, T> parse) {
        if (op == Op.CONTAINS) {
            throw new FilterCompileException("operator CONTAINS is not valid for column: " + column);
        }
        if (op == Op.IN) {
            // IN applies to comparable columns too (exact set membership via compareTo), not only text.
            final List<T> allowed = values.stream().map(parse).toList();
            return (key, row) -> {
                final T value = extract.apply(row, column);
                if (value == null) {
                    return false;
                }
                for (final T candidate : allowed) {
                    if (value.compareTo(candidate) == 0) {
                        return true;
                    }
                }
                return false;
            };
        }
        final T target = parse.apply(values.get(0));
        final IntPredicate accept = comparison(op);
        return (key, row) -> {
            final T value = extract.apply(row, column);
            return value != null && accept.test(value.compareTo(target));
        };
    }

    /** Maps an operator to a test on a {@link Comparable#compareTo} sign (compiled once, not per row). */
    private static IntPredicate comparison(final Op op) {
        return switch (op) {
            case EQ -> sign -> sign == 0;
            case NEQ -> sign -> sign != 0;
            case LT -> sign -> sign < 0;
            case LTE -> sign -> sign <= 0;
            case GT -> sign -> sign > 0;
            case GTE -> sign -> sign >= 0;
            default -> throw new FilterCompileException("operator " + op + " is not a comparison");
        };
    }

    // Carrier accessors used by the row predicates: a value of the wrong carrier type (a malformed
    // source row) or an absent column yields null → the clause fails closed, and nothing throws on the
    // row path. A NaN double is treated as absent so it can't satisfy an ordering comparison.

    private static @Nullable String asString(final FieldMap row, final String column) {
        return row.get(column) instanceof final String value ? value : null;
    }

    private static @Nullable Long asLong(final FieldMap row, final String column) {
        return row.get(column) instanceof final Long value ? value : null;
    }

    private static @Nullable Double asDouble(final FieldMap row, final String column) {
        return row.get(column) instanceof final Double value && !value.isNaN() ? value : null;
    }

    private static @Nullable BigDecimal asDecimal(final FieldMap row, final String column) {
        return row.get(column) instanceof final BigDecimal value ? value : null;
    }

    private static @Nullable Boolean asBool(final FieldMap row, final String column) {
        return row.get(column) instanceof final Boolean value ? value : null;
    }

    private static Long parseLong(final String value) {
        try {
            return Long.valueOf(value.trim());
        } catch (final NumberFormatException e) {
            throw new FilterCompileException("not an integer: " + value);
        }
    }

    private static Double parseDouble(final String value) {
        final double parsed;
        try {
            parsed = Double.parseDouble(value.trim());
        } catch (final NumberFormatException e) {
            throw new FilterCompileException("not a number: " + value);
        }
        if (!Double.isFinite(parsed)) {
            throw new FilterCompileException("not a finite number: " + value);
        }
        return parsed;
    }

    private static BigDecimal parseDecimal(final String value) {
        try {
            return new BigDecimal(value.trim());
        } catch (final NumberFormatException e) {
            throw new FilterCompileException("not a decimal: " + value);
        }
    }

    private static boolean parseBool(final String value) {
        final String trimmed = value.trim();
        if ("true".equalsIgnoreCase(trimmed)) {
            return true;
        }
        if ("false".equalsIgnoreCase(trimmed)) {
            return false;
        }
        throw new FilterCompileException("not a boolean: " + value);
    }
}
