/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FieldValuesTest {

    @Test
    void nullsSortFirst() {
        assertEquals(0, FieldValues.compare(null, null));
        assertTrue(FieldValues.compare(null, "x") < 0);
        assertTrue(FieldValues.compare("x", null) > 0);
    }

    @Test
    void numbersCompareAcrossCarrierTypes() {
        assertTrue(FieldValues.compare(1L, 2.0) < 0);
        assertEquals(0, FieldValues.compare(2L, new BigDecimal("2.00")));
        assertTrue(FieldValues.compare(2.5, 2L) > 0);
        assertTrue(FieldValues.compare(3.0f, 2L) > 0);
    }

    @Test
    void sameTypedComparablesUseNaturalOrder() {
        assertTrue(FieldValues.compare("a", "b") < 0);
        assertTrue(FieldValues.compare(Boolean.FALSE, Boolean.TRUE) < 0);
    }

    @Test
    void byteArraysCompareLexicographically() {
        assertTrue(FieldValues.compare(new byte[] {1, 2}, new byte[] {1, 3}) < 0);
        assertEquals(0, FieldValues.compare(new byte[] {1}, new byte[] {1}));
    }

    @Test
    void mismatchedNonNumericTypesFallBackToString() {
        assertEquals("a".compareTo("true"), FieldValues.compare("a", Boolean.TRUE));
    }

    /**
     * The pinned non-finite order (#128/#135): {@code null < NaN < -Infinity < finite < +Infinity}.
     * These used to THROW out of {@code BigDecimal.valueOf(double)}, killing a sort on the ingest
     * path; ordering them is the fix.
     */
    @Test
    void nonFiniteValuesOrderInsteadOfThrowing() {
        assertEquals(0, FieldValues.compare(Double.NaN, Double.NaN));
        assertTrue(FieldValues.compare(null, Double.NaN) < 0);          // null still sorts first
        assertTrue(FieldValues.compare(Double.NaN, Double.NEGATIVE_INFINITY) < 0);
        assertTrue(FieldValues.compare(Double.NaN, -1e308) < 0);
        assertTrue(FieldValues.compare(Double.NEGATIVE_INFINITY, -1e308) < 0);
        assertTrue(FieldValues.compare(1e308, Double.POSITIVE_INFINITY) < 0);
        assertEquals(0, FieldValues.compare(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY));
        assertTrue(FieldValues.compare(Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY) < 0);
        // Across carrier types too — an infinite Double against a Long is still ordered.
        assertTrue(FieldValues.compare(Double.POSITIVE_INFINITY, Long.MAX_VALUE) > 0);
        assertTrue(FieldValues.compare(Float.NaN, 0L) < 0);
        // The one currently-PASSING path that moves: a NaN against a non-number used to fall to the
        // string fallback and compare as "NaN"; it now sorts with the other non-values.
        assertTrue(FieldValues.compare(Double.NaN, "abc") < 0);
        assertTrue(FieldValues.compare("abc", Double.NaN) > 0);
    }

    /**
     * NaN sorts beside null because this order feeds RANKED WINDOWS: under a descending top-N the
     * `Double.compare` convention (NaN greatest) would let garbage fill the window and push valid
     * rows out — the pie's `value desc` subscription is the live case (#135).
     */
    @Test
    void nanRanksLowestSoADescendingWindowKeepsRealRows() {
        final List<Object> values = new ArrayList<>(Arrays.asList(5.0, Double.NaN, 10.0, null, 1.0));
        values.sort(Comparator.comparing(v -> v, FieldValues::compare).reversed());
        assertEquals(Arrays.asList(10.0, 5.0, 1.0, Double.NaN, null), values);
    }

    /** The finite path stays on BigDecimal, so -0.0 keeps comparing EQUAL to 0.0 (unchanged). */
    @Test
    void negativeZeroStillEqualsZero() {
        assertEquals(0, FieldValues.compare(-0.0, 0.0));
    }

    @Test
    void nonValueDetectionCoversNullAndNaNOnly() {
        assertTrue(FieldValues.isNonValue(null));
        assertTrue(FieldValues.isNonValue(Double.NaN));
        assertTrue(FieldValues.isNonValue(Float.NaN));
        assertFalse(FieldValues.isNonValue(Double.POSITIVE_INFINITY));   // an infinity IS a value
        assertFalse(FieldValues.isNonValue(0L));
    }
}
