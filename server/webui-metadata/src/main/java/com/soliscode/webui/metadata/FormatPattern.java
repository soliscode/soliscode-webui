/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

/**
 * Publish-time validation of an ICU/CLDR decimal pattern (ADR-0034 §2, §6).
 *
 * <p>This class <strong>parses and does not render</strong>. The server never turns a value into text —
 * that happens in the browser, in {@code client/packages/components/src/decimal-pattern.ts} — so all
 * publish owes an author is a precise answer to "is this a pattern this framework can render?", given
 * before the document is accepted rather than discovered per cell on a viewer's screen.
 *
 * <p><strong>Why this is hand-written rather than delegated to the JDK.</strong>
 * {@code java.text.DecimalFormat} implements most of this grammar, but it does not implement ICU's
 * {@code @} (significant digits) or {@code *} (padding) — and, critically, it does not reject them
 * either. It reads them as literal affix text:
 *
 * <pre>
 *   new DecimalFormat("@@@").format(1234.5678)          &rarr; @@@1235      not 3 significant digits
 *   new DecimalFormat("*_#,##0.00").format(1234.5678)   &rarr; *_1,234.57   not pad-to-width
 * </pre>
 *
 * <p>A validator built on it would therefore <em>agree</em> with a meaning the client does not share —
 * a check that cannot fail, which looks exactly like a check that passes. ADR-0034 §6 records the
 * alternative (narrow the grammar so the JDK fits) and why it was rejected. What keeps this
 * implementation honest instead is the shared corpus: {@code metadata/vectors/format/decimal.json} is
 * rendered by ICU4J in {@code FormatVectorTest} and by the TypeScript engine in its own suite, and
 * every pattern in it must parse here.
 *
 * <p>The grammar accepted is ICU's: an optional prefix, a digit skeleton, an optional suffix, and an
 * optional {@code ;} negative subpattern; {@code 0} and {@code #} digit places, {@code ,} grouping
 * (primary and secondary), {@code .}, {@code @} significant digits, {@code E} scientific notation,
 * {@code %} and {@code ‰} multipliers, {@code ¤} currency, {@code *} padding, and {@code '} quoting.
 */
public final class FormatPattern {

    /** The longest pattern worth accepting; a pattern is a layout, not a document. */
    private static final int MAX_LENGTH = 200;

    private FormatPattern() {
    }

    /** Why a pattern was refused — the message an author sees, so it names the character and the rule. */
    public static final class InvalidPatternException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        InvalidPatternException(final String message) {
            super(message);
        }
    }

    /**
     * Parse-check {@code pattern}, throwing {@link InvalidPatternException} if the client could not
     * render it.
     *
     * @param pattern an ICU decimal pattern
     * @return whether the pattern needs a currency code — true exactly when it contains {@code ¤},
     *         which is the condition ADR-0034 §6 requires a sibling {@code currency} for
     */
    public static boolean check(final String pattern) {
        if (pattern == null || pattern.isEmpty()) {
            throw new InvalidPatternException("format pattern is empty");
        }
        if (pattern.length() > MAX_LENGTH) {
            throw new InvalidPatternException("format pattern is longer than " + MAX_LENGTH + " characters");
        }
        final java.util.List<String> parts = splitSubpatterns(pattern);
        if (parts.size() > 2) {
            throw new InvalidPatternException("a format pattern has at most one ';'");
        }
        boolean currency = false;
        for (final String part : parts) {
            currency |= checkSubpattern(part);
        }
        return currency;
    }

    /** Split on an UNQUOTED {@code ;}; a quoted one is literal text and must not divide the pattern. */
    private static java.util.List<String> splitSubpatterns(final String src) {
        final java.util.List<String> out = new java.util.ArrayList<>();
        final StringBuilder current = new StringBuilder();
        boolean quoted = false;
        int i = 0;
        while (i < src.length()) {
            final char ch = src.charAt(i);
            if (ch == '\'' && i + 1 < src.length() && src.charAt(i + 1) == '\'') {
                current.append("''");
                i += 2;
                continue;
            }
            if (ch == '\'') {
                quoted = !quoted;
                current.append(ch);
                i += 1;
                continue;
            }
            if (ch == ';' && !quoted) {
                out.add(current.toString());
                current.setLength(0);
                i += 1;
                continue;
            }
            current.append(ch);
            i += 1;
        }
        out.add(current.toString());
        return out;
    }

    /** @return whether this subpattern carries a {@code ¤}. */
    private static boolean checkSubpattern(final String src) {
        final Affix prefix = readAffix(src, 0);
        final int afterNumber = readNumber(src, prefix.next);
        final Affix suffix = readAffix(src, afterNumber);
        if (suffix.next != src.length()) {
            throw new InvalidPatternException(
                    "unexpected '" + src.charAt(suffix.next) + "' in format pattern");
        }
        if (prefix.pad != 0 && suffix.pad != 0) {
            throw new InvalidPatternException("at most one pad specifier ('*') per subpattern");
        }
        return prefix.currency || suffix.currency;
    }

    /** An affix's scan result: where it ended, whether it held a {@code ¤}, and its pad character. */
    private record Affix(int next, boolean currency, char pad) {
    }

    private static Affix readAffix(final String src, final int from) {
        int i = from;
        boolean currency = false;
        char pad = 0;
        // Where the pad sat, and whether anything came after it. ICU allows the pad in one of four
        // places — before/after the prefix, before/after the suffix — so within an affix it must be
        // at one END: `0*_a` and `a*_0` are fine, `a*5a` names no position.
        int padAt = -1;
        int content = 0;
        while (i < src.length()) {
            final char ch = src.charAt(i);
            if (ch == '\'') {
                // A quoted run, or an escaped apostrophe, is affix CONTENT, and must be counted as such:
                // the pad-position rule measures what stands either side of the '*', and a literal
                // that does not count makes a mid-affix pad look like a leading one.
                i = quotedEnd(src, i);
                content++;
                continue;
            }
            // Every character the NUMBER part is built from ends the affix — any digit (a bare '5'
            // sets a rounding increment; a literal five is quoted), and '.'/',' (".0" is a
            // fraction-only pattern, not a literal dot followed by "0"). A '.' or ',' reached after
            // the number is therefore unreachable here, and the caller reports it: ICU's "unquoted
            // special character" for "0%.", and the reason a literal one is written "0'.'".
            if (endsAffix(ch)) {
                break;
            }
            if (ch == '*') {
                if (i + 1 >= src.length()) {
                    throw new InvalidPatternException("pad specifier '*' needs a pad character");
                }
                if (pad != 0) {
                    throw new InvalidPatternException("at most one pad specifier ('*') per subpattern");
                }
                pad = padCharacter(src, i);
                padAt = content;
                i += src.charAt(i + 1) == '\'' ? 4 : 2; // `*'x'` or `*x`
                continue;
            }
            if (ch == '¤') {
                content++;
                currency = true;
                i += currencyWidth(src, i);
                continue;
            }
            content++;
            i += 1;
        }
        if (pad != 0 && padAt != 0 && padAt != content) {
            throw new InvalidPatternException("a pad specifier '*' must begin or end its prefix or suffix");
        }
        return new Affix(i, currency, pad);
    }

    /**
     * The index just past the quoted run that opens at {@code from}, or past {@code ''}, an escaped
     * apostrophe.
     */
    private static int quotedEnd(final String src, final int from) {
        if (from + 1 < src.length() && src.charAt(from + 1) == '\'') {
            return from + 2;
        }
        final int close = src.indexOf('\'', from + 1);
        if (close < 0) {
            throw new InvalidPatternException("unterminated quote in format pattern");
        }
        return close + 1;
    }

    /** The width of the currency sign at {@code at}: a doubled {@code ¤¤} is consumed as one. */
    private static int currencyWidth(final String src, final int at) {
        return src.length() > at + 1 && src.charAt(at + 1) == '¤' ? 2 : 1;
    }

    /** Whether {@code ch} is one the NUMBER part is built from, which ends an affix (see readAffix). */
    private static boolean endsAffix(final char ch) {
        return ch == '#' || ch == '@' || ch == ';' || ch == '.' || ch == ',' || (ch >= '0' && ch <= '9');
    }

    /**
     * The pad character of the {@code *} at {@code star}, which the caller has checked is followed by
     * something. {@code *'a'#0} quotes the pad character, so {@code *'#,##0.00} opens a quote that never
     * closes.
     */
    private static char padCharacter(final String src, final int star) {
        if (src.charAt(star + 1) != '\'') {
            return src.charAt(star + 1);
        }
        final int close = src.indexOf('\'', star + 2);
        if (close < 0) {
            throw new InvalidPatternException("unterminated quote after pad specifier '*'");
        }
        if (close - (star + 2) != 1) {
            throw new InvalidPatternException("a pad specifier takes exactly one character");
        }
        return src.charAt(star + 2);
    }

    /**
     * Scan the digit skeleton, and enforce the three rules a skeleton can break.
     *
     * @return the index just past the number part
     */
    private static int readNumber(final String src, final int from) {
        int i = from;
        final StringBuilder integer = new StringBuilder();
        final StringBuilder fraction = new StringBuilder();
        final java.util.List<Integer> groupPositions = new java.util.ArrayList<>();
        boolean sawDot = false;
        while (i < src.length()) {
            final char ch = src.charAt(i);
            if (ch == '0' || ch == '#' || ch == '@' || (ch >= '1' && ch <= '9')) {
                (sawDot ? fraction : integer).append(ch);
                i += 1;
                continue;
            }
            if (ch == ',') {
                if (sawDot) {
                    throw new InvalidPatternException("grouping separator ',' in the fraction part");
                }
                groupPositions.add(integer.length());
                i += 1;
                continue;
            }
            if (ch == '.') {
                if (sawDot) {
                    throw new InvalidPatternException("more than one decimal separator '.'");
                }
                sawDot = true;
                i += 1;
                continue;
            }
            break;
        }
        if (integer.isEmpty() && fraction.isEmpty()) {
            throw new InvalidPatternException(
                    "format pattern has no digit placeholders ('0', '#' or '@')");
        }
        checkGrouping(groupPositions, integer.length());
        checkDigitOrder(integer.toString(), fraction.toString());
        checkSkeleton(integer.toString() + fraction);
        return readExponent(src, i, !groupPositions.isEmpty());
    }

    /**
     * ICU's separator rules. A LEADING comma is legal and means grouping by one ({@code ,0} renders
     * {@code 1,2,3,5}); a TRAILING one silently turns grouping off, and a doubled one asks for a group
     * of width zero. Both are typos an author reaches easily and neither used to be refused.
     */
    private static void checkGrouping(final java.util.List<Integer> positions, final int intLength) {
        for (int i = 0; i < positions.size(); i++) {
            final int at = positions.get(i);
            if (i > 0 && at == positions.get(i - 1)) {
                throw new InvalidPatternException("two adjacent grouping separators ','"
                        + " (a group of width zero)");
            }
            if (at == intLength) {
                // No integer place follows. ",0" is fine (grouping by one) because a digit does
                // follow; ",.0" and "0,.0" are not, and an `intLength > 0` guard lets them through.
                throw new InvalidPatternException("a trailing grouping separator ','");
            }
        }
    }

    /**
     * ICU's digit ordering: optional places sit OUTSIDE required ones.
     *
     * <p>{@code #} may only precede {@code 0} before the decimal separator and only follow it after,
     * because an optional place inside a run of required ones has no meaning. {@code #,##0#} reads as
     * a wider integer part and renders {@code 123,4568} — the separator in the wrong place, from a
     * pattern no author would diagnose from its output.
     */
    private static void checkDigitOrder(final String intPart, final String fracPart) {
        if (fracPart.indexOf('@') >= 0) {
            // Significant digits are a count, not a position, so they mean nothing after the point.
            // "@@.#" is legal — the '@' run is in the integer part — but "0.@" is not.
            throw new InvalidPatternException("'@' cannot appear after the decimal separator");
        }
        boolean required = false;
        for (int i = 0; i < intPart.length(); i++) {
            final char ch = intPart.charAt(i);
            if (ch == '0' || (ch >= '1' && ch <= '9')) {
                required = true;
            } else if (ch == '#' && required) {
                throw new InvalidPatternException("'#' cannot follow '0' before the decimal separator");
            }
        }
        boolean optional = false;
        for (int i = 0; i < fracPart.length(); i++) {
            final char ch = fracPart.charAt(i);
            if (ch == '#') {
                optional = true;
            } else if ((ch == '0' || (ch >= '1' && ch <= '9')) && optional) {
                throw new InvalidPatternException("'0' cannot follow '#' after the decimal separator");
            }
        }
    }

    /** {@code @} and {@code 0} are different rounding strategies and cannot be combined. */
    private static void checkSkeleton(final String skeleton) {
        final int firstAt = skeleton.indexOf('@');
        if (firstAt < 0) {
            return;
        }
        for (int i = 0; i < skeleton.length(); i++) {
            final char ch = skeleton.charAt(i);
            if (ch >= '0' && ch <= '9') {
                // Any literal digit, not just '0': `@@5` sets a rounding increment AND a significant
                // count, two mutually exclusive strategies, and rendered with the `@@` ignored.
                throw new InvalidPatternException(
                        "significant-digit ('@') and digit ('0') forms cannot be combined");
            }
        }
        final int lastAt = skeleton.lastIndexOf('@');
        if (skeleton.substring(firstAt, lastAt).indexOf('#') >= 0) {
            throw new InvalidPatternException("'#' may not appear between '@' placeholders");
        }
    }

    private static int readExponent(final String src, final int from, final boolean grouped) {
        if (from >= src.length() || src.charAt(from) != 'E') {
            return from;
        }
        if (grouped) {
            // "#,##0E0" reads as entirely sensible and is not: scientific notation has no integer
            // run to group, so ICU refuses the combination rather than ignoring one half of it.
            throw new InvalidPatternException(
                    "a grouping separator ',' cannot be combined with scientific notation 'E'");
        }
        int i = from + 1;
        if (i < src.length() && src.charAt(i) == '+') {
            i += 1;
        }
        int digits = 0;
        while (i < src.length() && src.charAt(i) == '0') {
            digits += 1;
            i += 1;
        }
        if (digits == 0) {
            throw new InvalidPatternException("'E' must be followed by at least one '0'");
        }
        return i;
    }
}
