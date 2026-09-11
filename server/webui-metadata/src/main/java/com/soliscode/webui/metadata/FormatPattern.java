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
        while (i < src.length()) {
            final char ch = src.charAt(i);
            if (ch == '\'') {
                if (i + 1 < src.length() && src.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                final int close = src.indexOf('\'', i + 1);
                if (close < 0) {
                    throw new InvalidPatternException("unterminated quote in format pattern");
                }
                i = close + 1;
                continue;
            }
            if (ch == '0' || ch == '#' || ch == '@' || ch == ';') {
                break;
            }
            if (ch == '*') {
                if (i + 1 >= src.length()) {
                    throw new InvalidPatternException("pad specifier '*' needs a pad character");
                }
                if (pad != 0) {
                    throw new InvalidPatternException("at most one pad specifier ('*') per subpattern");
                }
                pad = src.charAt(i + 1);
                i += 2;
                continue;
            }
            if (ch == '¤') {
                currency = true;
                i += src.length() > i + 1 && src.charAt(i + 1) == '¤' ? 2 : 1;
                continue;
            }
            i += 1;
        }
        return new Affix(i, currency, pad);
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
        boolean sawDot = false;
        boolean sawGroup = false;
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
                sawGroup = true;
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
        if (sawGroup && integer.isEmpty()) {
            throw new InvalidPatternException("grouping separator ',' with no integer digits");
        }
        checkSkeleton(integer.toString() + fraction);
        return readExponent(src, i);
    }

    /** {@code @} and {@code 0} are different rounding strategies and cannot be combined. */
    private static void checkSkeleton(final String skeleton) {
        final int firstAt = skeleton.indexOf('@');
        if (firstAt < 0) {
            return;
        }
        if (skeleton.indexOf('0') >= 0) {
            throw new InvalidPatternException(
                    "significant-digit ('@') and fraction-digit ('0') forms cannot be combined");
        }
        final int lastAt = skeleton.lastIndexOf('@');
        if (skeleton.substring(firstAt, lastAt).indexOf('#') >= 0) {
            throw new InvalidPatternException("'#' may not appear between '@' placeholders");
        }
    }

    private static int readExponent(final String src, final int from) {
        if (from >= src.length() || src.charAt(from) != 'E') {
            return from;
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
