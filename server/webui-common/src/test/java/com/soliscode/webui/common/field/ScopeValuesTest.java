/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one comparison four call sites share, and the canonical form behind it (ADR-0035 §7, #186).
 *
 * <p>Tested here rather than through any of those sites because the property is about the VALUES: a
 * scope's decimal is canonical by construction and a row's carries whatever scale the source produced,
 * so the rule has to hold for every pairing of the two, not for the one pairing a given site happens to
 * see.
 */
final class ScopeValuesTest {

    /** The defect itself: equality says no, and a scope that says no renders an empty panel. */
    @Test
    void aRowMatchesAScopeOfTheSameValueAtADifferentScale() {
        final Object scope = ScopeValues.canonical(new BigDecimal("1.5"));

        assertNotEquals(new BigDecimal("1.50"), scope, "premise: equals is scale-sensitive");
        assertTrue(ScopeValues.matches(new BigDecimal("1.50"), scope));
        assertTrue(ScopeValues.matches(new BigDecimal("1.5000"), scope));
        assertTrue(ScopeValues.matches(new BigDecimal("1.5"), scope));
    }

    /** Numeric, not lenient: a different value is still a different value. */
    @Test
    void aDifferentValueDoesNotMatch() {
        assertFalse(ScopeValues.matches(new BigDecimal("1.6"), ScopeValues.canonical(new BigDecimal("1.5"))));
    }

    /**
     * A null row value is out of scope, never "no opinion".
     *
     * <p>The ingest guard drops a row that does not carry the column its stream is scoped by, on the
     * grounds that admitting it is the fail-open direction and is also exactly what a mis-keyed scope
     * looks like. That behaviour has to survive this comparison moving underneath it.
     */
    @Test
    void anAbsentRowValueIsOutOfScope() {
        assertFalse(ScopeValues.matches(null, new BigDecimal("1.5")));
        assertFalse(ScopeValues.matches(null, "anything"));
        assertFalse(ScopeValues.matches(null, null));
    }

    /**
     * The numeric branch needs BOTH operands to be decimals.
     *
     * <p>The earliest call site has no schema to consult, so it cannot assume the row side is a
     * BigDecimal. A plugin that puts a Double in a decimal column must get a false here, not a
     * ClassCastException thrown out of the ingest path while it holds the table's write lock.
     */
    @Test
    void aMixedCarrierPairDoesNotThrow() {
        assertFalse(ScopeValues.matches(1.5d, new BigDecimal("1.5")));
        assertFalse(ScopeValues.matches("1.5", new BigDecimal("1.5")));
        assertFalse(ScopeValues.matches(new BigDecimal("1.5"), 1.5d));
    }

    /** Everything that is not a decimal keeps the value equality FieldMap already uses. */
    @Test
    void nonDecimalsKeepFieldMapValueEquality() {
        assertTrue(ScopeValues.matches(4821L, 4821L));
        assertFalse(ScopeValues.matches(4821L, 4822L));
        assertTrue(ScopeValues.matches("alice", "alice"));
        assertTrue(ScopeValues.matches(new byte[] {1, 2}, new byte[] {1, 2}), "bytes compare by content");
        assertFalse(ScopeValues.matches(new byte[] {1, 2}, new byte[] {1, 3}));
    }

    /**
     * float64 is deliberately NOT unified: ±0.0 stay apart, matching the `filter` channel.
     *
     * <p>Pinned because the intuitive "fix" is to unify them, and doing so here would make `params`
     * and `filter` disagree about float64 exactly as they disagreed about decimal.
     */
    @Test
    void floatZeroSignsStayApartAsFilterKeepsThem() {
        assertFalse(ScopeValues.matches(-0.0d, 0.0d));
        assertTrue(ScopeValues.matches(Double.NaN, Double.NaN), "and NaN keeps matching itself");
    }

    /**
     * The canonical form is the one that survives the decimal wire carrier.
     *
     * <p>`FieldValues` encodes with toPlainString() and decodes with new BigDecimal(String). A bare
     * stripTrailingZeros() gives 100 a NEGATIVE scale, which returns as scale-0 and unequal — the split
     * identity this rule exists to prevent, reintroduced at the first wire crossing.
     */
    @Test
    void theCanonicalFormSurvivesTheDecimalWireRoundTrip() {
        for (final String spelling : new String[] {"100", "100.00", "1.50", "0.000", "1230000", "0.00012300"}) {
            final BigDecimal canonical = (BigDecimal) ScopeValues.canonical(new BigDecimal(spelling));
            final BigDecimal roundTripped = new BigDecimal(canonical.toPlainString());

            assertEquals(canonical, roundTripped, spelling + " must survive encode/decode");
            assertEquals(canonical.hashCode(), roundTripped.hashCode(), spelling + " must hash alike");
            assertTrue(canonical.scale() >= 0, spelling + " must not canonicalise to a negative scale");
        }
    }

    /** Two spellings of one scope are ONE key — the property every scope-keyed map depends on. */
    @Test
    void twoSpellingsOfOneScopeAreOneKey() {
        assertEquals(ScopeValues.canonical(new BigDecimal("100")), ScopeValues.canonical(new BigDecimal("100.00")));
        assertEquals(ScopeValues.canonical(new BigDecimal("1.50")), ScopeValues.canonical(new BigDecimal("1.5")));
        assertEquals(ScopeValues.canonical(new BigDecimal("-0.0")), ScopeValues.canonical(new BigDecimal("0")));
    }

    /** Idempotent, which is what lets a decoder re-apply it without becoming a second dialect. */
    @Test
    void canonicalisationIsIdempotent() {
        final Object once = ScopeValues.canonical(new BigDecimal("100.00"));
        assertEquals(once, ScopeValues.canonical(once));
    }

    /** Anything that is not a decimal passes through untouched. */
    @Test
    void aNonDecimalIsUnchanged() {
        assertEquals("alice", ScopeValues.canonical("alice"));
        assertEquals(4821L, ScopeValues.canonical(4821L));
    }
}
