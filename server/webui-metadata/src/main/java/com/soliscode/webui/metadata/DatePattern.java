/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Map;

/**
 * Publish-time validation of a Unicode LDML date pattern (ADR-0034 §2, UTS #35).
 *
 * <p>The counterpart to {@link FormatPattern}, and parse-only for the same reason: the server never
 * turns a value into text. What publish owes an author is a precise answer to "is this a pattern this
 * framework can render?", given before the document is accepted rather than discovered per cell.
 *
 * <p><b>The subset is deliberate, and narrower than ICU's.</b> Every symbol accepted here resolves
 * through an {@code Intl.DateTimeFormat} field in the browser, which is what keeps the calendar, the
 * locale and the time-zone database someone else's problem. A symbol {@code Intl} has no field for —
 * day-of-year, week-of-year, the generic zone forms, the TEXTUAL quarter — is refused by NAME rather
 * than approximated or, worse, treated as a literal: {@code D} left out of the accepted set would
 * render a literal {@code D} in every cell, which is the silent-wrong-answer shape this project keeps
 * finding. An approximated date field is a wrong date, and a wrong date is worse than a refused
 * pattern.
 *
 * <p>The accepted set and its widths are mirrored exactly in
 * {@code client/packages/components/src/date-pattern.ts}, and the two are held to one corpus by
 * {@code metadata/vectors/format/date-rejects.json}.
 */
public final class DatePattern {

    /** Mirrors {@link FormatPattern}'s cap and the TS engine's. */
    private static final int MAX_LENGTH = 200;

    /** Field symbol → the most repetitions it accepts. */
    private static final Map<Character, Integer> FIELD_WIDTHS = Map.ofEntries(
            Map.entry('G', 5), Map.entry('y', 9), Map.entry('Q', 2), Map.entry('M', 5),
            Map.entry('d', 2), Map.entry('E', 5), Map.entry('a', 4), Map.entry('h', 2),
            Map.entry('H', 2), Map.entry('K', 2), Map.entry('k', 2), Map.entry('m', 2),
            Map.entry('s', 2), Map.entry('S', 9), Map.entry('z', 4), Map.entry('Z', 4),
            Map.entry('X', 3));

    /** Reserved LDML letters this framework refuses, with the name an author will recognise. */
    private static final Map<Character, String> UNSUPPORTED = Map.ofEntries(
            Map.entry('D', "day-of-year"), Map.entry('F', "day-of-week-in-month"),
            Map.entry('w', "week-of-year"), Map.entry('W', "week-of-month"),
            Map.entry('e', "local day-of-week"), Map.entry('c', "stand-alone day-of-week"),
            Map.entry('v', "generic time zone"), Map.entry('V', "time-zone id"),
            Map.entry('O', "localized GMT offset"), Map.entry('A', "milliseconds-in-day"),
            Map.entry('u', "extended year"), Map.entry('U', "cyclic year"),
            Map.entry('r', "related year"), Map.entry('g', "modified Julian day"),
            Map.entry('b', "extended day period"), Map.entry('B', "flexible day period"),
            Map.entry('j', "locale hour"), Map.entry('J', "locale hour, no day period"),
            Map.entry('C', "locale hour, preferred"), Map.entry('L', "stand-alone month"),
            Map.entry('q', "stand-alone quarter"), Map.entry('Y', "week-based year"));

    private DatePattern() {
    }

    /** Why a pattern was refused — the message an author sees, so it names the symbol and the rule. */
    public static final class InvalidPatternException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        InvalidPatternException(final String message) {
            super(message);
        }
    }

    private static boolean isPatternLetter(final char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
    }

    /**
     * Parse-check {@code pattern}, throwing {@link InvalidPatternException} if the client could not
     * render it.
     *
     * @param pattern an LDML date pattern
     */
    public static void check(final String pattern) {
        if (pattern == null || pattern.isEmpty()) {
            throw new InvalidPatternException("date format pattern is empty");
        }
        if (pattern.length() > MAX_LENGTH) {
            throw new InvalidPatternException(
                    "date format pattern is longer than " + MAX_LENGTH + " characters");
        }
        int i = 0;
        int fields = 0;
        while (i < pattern.length()) {
            final char ch = pattern.charAt(i);
            if (ch == '\'') {
                i = skipQuoted(pattern, i);
                continue;
            }
            if (!isPatternLetter(ch)) {
                i += 1;
                continue;
            }
            int width = 0;
            while (i + width < pattern.length() && pattern.charAt(i + width) == ch) {
                width += 1;
            }
            checkField(ch, width);
            fields += 1;
            i += width;
        }
        if (fields == 0) {
            // An all-literal date pattern renders the same text for every row. ICU allows it; an
            // author who wrote one made a mistake with a plausible-looking output.
            throw new InvalidPatternException("date format pattern has no date fields");
        }
    }

    /** One run of a pattern letter: a field this framework renders, at a width it supports. */
    private static void checkField(final char ch, final int width) {
        final String unsupported = UNSUPPORTED.get(ch);
        if (unsupported != null) {
            throw new InvalidPatternException("'" + ch + "' (" + unsupported
                    + ") is not a field this framework renders; quote it ('" + ch + "') for a literal");
        }
        final Integer max = FIELD_WIDTHS.get(ch);
        if (max == null) {
            throw new InvalidPatternException("'" + ch
                    + "' is a reserved pattern letter with no meaning; quote it ('" + ch
                    + "') for a literal");
        }
        if (width > max) {
            throw new InvalidPatternException("'" + ch + "' accepts at most " + max + " repetitions");
        }
    }

    /** @return the index just past a quoted run, treating {@code ''} as one apostrophe. */
    private static int skipQuoted(final String src, final int from) {
        if (from + 1 < src.length() && src.charAt(from + 1) == '\'') {
            return from + 2;
        }
        int i = from + 1;
        while (i < src.length()) {
            if (src.charAt(i) == '\'') {
                if (i + 1 < src.length() && src.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i += 1;
        }
        throw new InvalidPatternException("unterminated quote in date format pattern");
    }
}
