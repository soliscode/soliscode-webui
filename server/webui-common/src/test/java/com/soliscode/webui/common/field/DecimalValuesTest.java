/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two costs of reading someone else's decimal, and the two bounds that are not interchangeable.
 *
 * <p>Tested at the BOUNDARY rather than with an absurd value, because an absurd value passes whatever
 * the bound happens to be — a test that only tries a million digits cannot tell {@code >} from
 * {@code >=}, and cannot tell a bound of 1024 from one of 65536. The callers' own tests use absurd
 * values to assert the COST; these assert the rule.
 */
final class DecimalValuesTest {

    private static final int MAX = 32;

    /** Exactly at the bound is in; one past it is out. */
    @Test
    void theTextBoundIsInclusive() {
        assertNotNull(DecimalValues.parseBounded("9".repeat(MAX), MAX), "exactly at the bound is fine");
        assertNull(DecimalValues.parseBounded("9".repeat(MAX + 1), MAX), "one past it is not");
    }

    @Test
    void aValueWithinTheBoundParsesExactly() {
        assertEquals(new BigDecimal("1.50"), DecimalValues.parseBounded("1.50", MAX),
                "parsing only — the scale it was written with survives, because a row keeps its own");
    }

    @Test
    void whatIsNotADecimalIsNull() {
        assertNull(DecimalValues.parseBounded("not a decimal", MAX));
        assertNull(DecimalValues.parseBounded("", MAX));
        assertNull(DecimalValues.parseBounded(null, MAX), "a null text is refused, not thrown on");
    }

    /**
     * The scale bound is a SEPARATE bound, and the text bound does not imply it.
     *
     * <p>This is the pairing that matters: {@code 1E-2000000000} is thirteen characters, so it passes
     * any sane text bound, and its {@code toPlainString()} is two billion — an OutOfMemoryError, which
     * is an Error and so survives a {@code catch (RuntimeException)}. A caller that will render the
     * value needs both bounds; one that only compares it needs the first.
     */
    @Test
    void aShortTextCanCarryAnUnrenderableScale() {
        final String thirteenCharacters = "1E-2000000000";
        assertEquals(13, thirteenCharacters.length());

        assertNotNull(DecimalValues.parseBounded(thirteenCharacters, MAX),
                "the text bound alone admits it — which is the trap");
        assertNull(DecimalValues.parseBounded(thirteenCharacters, MAX, 1000),
                "the scale bound is what refuses it");
    }

    /** Both signs of scale render, so both are bounded. */
    @Test
    void theScaleBoundCoversBothDirections() {
        assertNull(DecimalValues.parseBounded("1E-2000000000", MAX, 1000), "a huge positive scale");
        assertNull(DecimalValues.parseBounded("1E+2000000000", MAX, 1000), "...and a huge negative one");
        assertNotNull(DecimalValues.parseBounded("1.5", MAX, 1000), "an ordinary one is fine");
    }

    /** The scale bound is inclusive at its edge too. */
    @Test
    void theScaleBoundIsInclusive() {
        assertNotNull(DecimalValues.parseBounded("1E-100", MAX, 100), "scale exactly 100 is in");
        assertNull(DecimalValues.parseBounded("1E-101", MAX, 100), "scale 101 is out");
    }

    /** Rendering a value inside the scale bound is cheap — the property the bound exists to buy. */
    @Test
    void aBoundedValueIsCheapToRender() {
        final BigDecimal parsed = DecimalValues.parseBounded("1E-1000", 16, 1000);
        assertNotNull(parsed);

        final long start = System.nanoTime();
        final String plain = parsed.toPlainString();
        final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

        assertTrue(plain.length() < 1100, "a bounded scale renders to a bounded string");
        assertTrue(elapsedMillis < 1_000L, "and does it quickly, in " + elapsedMillis + "ms");
    }
}
