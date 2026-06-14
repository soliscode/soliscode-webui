package com.soliscode.webui.view;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
