/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The affix and field scans of {@link FormatPattern} and {@link DatePattern} that the shared format
 * vectors leave untaken: escaped apostrophes, a quoted pad character, a pad mid-affix, and the length and
 * reserved-letter refusals. Each asserts the message, not merely that the pattern is refused.
 */
final class PatternEdgesTest {

    private static String refusal(final Runnable check) {
        return assertThrows(IllegalArgumentException.class, check::run).getMessage();
    }

    @Test
    void anEscapedApostropheIsAffixContent() {
        assertFalse(FormatPattern.check("''#0"));
        // Counted as content, so a pad after it is mid-affix. Mutation: skip counting it → accepted as
        // a leading pad.
        assertEquals("a pad specifier '*' must begin or end its prefix or suffix",
                refusal(() -> FormatPattern.check("''*_a#0")));
    }

    @Test
    void aQuotedPadCharacterIsOneCharacter() {
        assertFalse(FormatPattern.check("*'x'#0"));
        assertEquals("a pad specifier takes exactly one character", refusal(() -> FormatPattern.check("*'xy'#0")));
    }

    @Test
    void aPadBetweenTwoLiteralsNamesNoPosition() {
        assertEquals("a pad specifier '*' must begin or end its prefix or suffix",
                refusal(() -> FormatPattern.check("a*_b#0")));
    }

    @Test
    void aDoubledCurrencySignStillNeedsACurrency() {
        assertTrue(FormatPattern.check("¤¤#,##0.00"));
    }

    @Test
    void aDigitAfterTheSuffixIsUnexpected() {
        assertEquals("unexpected '0' in format pattern", refusal(() -> FormatPattern.check("0%0")));
    }

    @Test
    void aDatePatternPastTheLengthCapIsRefused() {
        assertEquals("date format pattern is longer than 200 characters",
                refusal(() -> DatePattern.check("y".repeat(4) + " ".repeat(197))));
    }

    @Test
    void aReservedLetterWithNoMeaningIsRefused() {
        assertEquals("'f' is a reserved pattern letter with no meaning; quote it ('f') for a literal",
                refusal(() -> DatePattern.check("yyyy f")));
    }

    @Test
    void anEscapedApostropheInADatePatternIsALiteral() {
        assertDoesNotThrow(() -> DatePattern.check("dd ''yy"));
    }
}
