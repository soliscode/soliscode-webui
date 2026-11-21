/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** #264: a client's text in a log line can neither start a line nor pass for one of ours. */
class UntrustedTextTest {

    @Test
    void lineBreaksOfEveryKindAreEscaped() {
        assertEquals("a\\u000D\\u000Ab", UntrustedText.forLog("a\r\nb", 100));
        final String separators = "a\u0085b" + cp(0x2028) + "c" + cp(0x2029) + "d";
        assertEquals("a\\u0085b\\u2028c\\u2029d", UntrustedText.forLog(separators, 100));
    }

    @Test
    void otherControlsAndBidiOverridesAreEscaped() {
        final String terminal = "\0\t\u001B[31m\u007F"; // escapes intended
        assertEquals("\\u0000\\u0009\\u001B[31m\\u007F", UntrustedText.forLog(terminal, 100));
        final String bidi = "x" + cp(0x202E) + "exe.txt" + cp(0x2066) + cp(0x200F) + cp(0x061C);
        assertEquals("x\\u202Eexe.txt\\u2066\\u200F\\u061C", UntrustedText.forLog(bidi, 100));
    }

    @Test
    void invisibleFormattingAndLoneSurrogatesAreEscapedByCategoryNotByList() {
        // Zero-width space and joiner, word joiner, BOM, soft hyphen: none splits a line, all disguise one.
        final String invisible = "a" + cp(0x200B) + cp(0x200D) + cp(0x2060) + cp(0xFEFF) + cp(0x00AD) + "b";
        assertEquals("a\\u200B\\u200D\\u2060\\uFEFF\\u00ADb", UntrustedText.forLog(invisible, 100));
        // JSON can carry half a surrogate pair; a JSON log encoder may emit it as invalid UTF-8.
        assertEquals("x\\uD800y", UntrustedText.forLog("x" + (char) 0xD800 + "y", 100));
    }

    @Test
    void aQuoteIsEscapedSoAQuotedDetailCannotBeClosedFromInside() {
        assertEquals("a\\\"level=ERROR", UntrustedText.forLog("a\"level=ERROR", 100));
    }

    @Test
    void aBackslashIsDoubledSoAClientCannotTypeAnEscapeOfOurs() {
        // A client typing backslash-u-000A would pass for an escaped newline; doubled, it cannot.
        assertEquals("\\\\u000A", UntrustedText.forLog("\\u000A", 100));
    }

    @Test
    void ordinaryTextIncludingNonAsciiPassesUnchanged() {
        assertEquals("token rejected: Signed JWT rejected — é 日本 😀",
                UntrustedText.forLog("token rejected: Signed JWT rejected — é 日本 😀", 100));
    }

    @Test
    void cutOnACodePointBoundarySayingHowMuchWent() {
        assertEquals("ab…[+3 code points]", UntrustedText.forLog("abcde", 2));
        // The emoji is two chars and one code point: kept whole, never split into a lone surrogate.
        assertEquals("a😀…[+1 code points]", UntrustedText.forLog("a😀b", 2));
        assertEquals("abc", UntrustedText.forLog("abc", 3));
    }

    /** Built at run time: a bidi control written into the source is what Error Prone forbids. */
    private static String cp(final int codePoint) {
        return Character.toString(codePoint);
    }

    @Test
    void nullIsSaidRatherThanThrown() {
        assertEquals("null", UntrustedText.forLog(null, 10));
    }
}
