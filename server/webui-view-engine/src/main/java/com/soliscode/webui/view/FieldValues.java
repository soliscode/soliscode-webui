/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * Total ordering over {@link com.soliscode.webui.common.field.FieldMap} carrier values, shared by
 * view sorting and by the indexed aggregates (view-engine.md §Order, §Indexed aggregates) — one
 * order, deliberately not two that could drift. Numbers compare numerically across
 * {@code Long}/{@code Double}/{@code BigDecimal}; same-typed {@link Comparable}s (strings,
 * booleans) use natural order; byte arrays compare lexicographically. Deterministic for any pair
 * (doc 06 determinism).
 *
 * <p>The pinned order is <b>{@code null < NaN < -Infinity < finite < +Infinity}</b> (#128/#135).
 * {@code NaN} sorts beside {@code null} because it is not a number at all: this ordering feeds
 * RANKED WINDOWS, and NaN-as-greatest (the {@link Double#compare} convention) would let garbage
 * fill a descending top-N and push valid rows out of it. {@code ±Infinity} by contrast stays
 * rankable at the extremes — it IS a value, and demoting it would misreport the data.
 *
 * <p>Every FINITE comparison is unchanged: the finite path stays on {@link BigDecimal} (so
 * {@code -0.0} compares equal to {@code 0.0}, as before) and only the non-finite values are
 * special-cased ahead of it. Previously those threw out of {@code BigDecimal.valueOf(double)},
 * killing a sort on the ingest path (#128); the one currently-passing path that moves is the
 * mixed-carrier fallback, where a {@code NaN} used to compare as the string {@code "NaN"}.
 */
public final class FieldValues {

    /** Rank of the "non-values" that sort ahead of every number: null first, then NaN. */
    private static final int RANK_NULL = 0;
    private static final int RANK_NAN = 1;
    private static final int RANK_VALUE = 2;

    private FieldValues() {
    }

    /**
     * True for a carrier value that cannot be ranked as a number: {@code null} or {@code NaN}.
     *
     * @param v a field carrier value, or {@code null} for an absent value
     * @return {@code true} if {@code v} is {@code null} or a {@code Double}/{@code Float} {@code NaN}
     */
    public static boolean isNonValue(final @Nullable Object v) {
        return v == null || (v instanceof final Double d && d.isNaN())
                || (v instanceof final Float f && f.isNaN());
    }

    /**
     * Compares two carrier values in the pinned total order described on this class
     * ({@code null < NaN < -Infinity < finite < +Infinity}); two {@code null}s, or two {@code NaN}s, compare equal.
     *
     * @param a the first carrier value, or {@code null}
     * @param b the second carrier value, or {@code null}
     * @return a negative number, zero or a positive number as {@code a} sorts before, with, or after {@code b}
     */
    public static int compare(final @Nullable Object a, final @Nullable Object b) {
        final int rankA = rank(a);
        final int rankB = rank(b);
        if (rankA != rankB) {
            return Integer.compare(rankA, rankB);
        }
        if (rankA != RANK_VALUE) {
            return 0;   // null == null, NaN == NaN (a total order needs them equal to themselves)
        }
        // Both rank as values here, and rank() puts null at RANK_NULL, so neither is null.
        return compareValues(Objects.requireNonNull(a, "a value-ranked a"),
                Objects.requireNonNull(b, "a value-ranked b"));
    }

    private static int rank(final @Nullable Object v) {
        if (v == null) {
            return RANK_NULL;
        }
        return isNonValue(v) ? RANK_NAN : RANK_VALUE;
    }

    private static int compareValues(final Object a, final Object b) {
        if (a instanceof final byte[] ba && b instanceof final byte[] bb) {
            return Arrays.compare(ba, bb);
        }
        if (a instanceof final Number na && b instanceof final Number nb) {
            // ±Infinity has no BigDecimal, so it is ordered ahead of the conversion; two infinities
            // of the same sign are equal, and a finite value sits between them.
            final int infA = infiniteSign(na);
            final int infB = infiniteSign(nb);
            if (infA != 0 || infB != 0) {
                return Integer.compare(infA, infB);
            }
            return toBigDecimal(na).compareTo(toBigDecimal(nb));
        }
        if (a.getClass() == b.getClass() && a instanceof final Comparable<?> ca) {
            @SuppressWarnings("unchecked")
            final Comparable<Object> comparable = (Comparable<Object>) ca;
            return comparable.compareTo(b);
        }
        return a.toString().compareTo(b.toString());
    }

    /** -1 for -Infinity, +1 for +Infinity, 0 for a finite number (which then sorts between them). */
    private static int infiniteSign(final Number n) {
        final double d = n instanceof Double || n instanceof Float ? n.doubleValue() : 0.0;
        if (Double.isInfinite(d)) {
            return d > 0 ? 1 : -1;
        }
        return 0;
    }

    private static BigDecimal toBigDecimal(final Number n) {
        if (n instanceof final BigDecimal bd) {
            return bd;
        }
        if (n instanceof Double || n instanceof Float) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        return BigDecimal.valueOf(n.longValue());
    }
}
