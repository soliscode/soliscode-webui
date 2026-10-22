package com.soliscode.webui.monolith;

/**
 * Makes text a client chose safe to put in a log line (#264).
 *
 * <p>Logback's patterns do not escape anything, so a CR or LF in a logged value starts a new line that
 * a reader — or a log shipper splitting on newlines — takes for the server's own. The rejected-HELLO
 * line is the live case: Nimbus checks a token's {@code typ} header BEFORE its signature and reports it
 * verbatim ({@code "JOSE header typ (type) <value> not allowed"}), so an unauthenticated client chose
 * part of every such line.
 *
 * <p>Escaped as {@code \}{@code uXXXX}: every ISO control (C0, DEL, C1 — CR, LF, TAB and NEL among
 * them), the Unicode line and paragraph separators, and the bidirectional controls, which reorder how
 * a line DISPLAYS without adding one. The backslash itself is doubled, so an escape in the output is
 * always this method's and a client cannot type one that reads as another. Truncated on a code-point
 * boundary, saying how much was cut: the length of a line is the client's choice too.
 */
final class UntrustedText {

    private UntrustedText() {
    }

    /** {@code raw}, escaped and cut to at most {@code maxCodePoints} code points of the original. */
    static String forLog(final String raw, final int maxCodePoints) {
        if (raw == null) {
            return "null";
        }
        final StringBuilder out = new StringBuilder(Math.min(raw.length(), maxCodePoints) + 16);
        int kept = 0;
        int index = 0;
        while (index < raw.length()) {
            if (kept == maxCodePoints) {
                final int rest = raw.codePointCount(index, raw.length());
                return out.append("…[+").append(rest).append(" chars]").toString();
            }
            final int cp = raw.codePointAt(index);
            if (cp == '\\') {
                out.append("\\\\");
            } else if (mustEscape(cp)) {
                out.append(String.format("\\u%04X", cp));
            } else {
                out.appendCodePoint(cp);
            }
            index += Character.charCount(cp);
            kept++;
        }
        return out.toString();
    }

    private static boolean mustEscape(final int cp) {
        // Code points as numbers: an escape in a char literal becomes the character itself in the
        // source, and a bidi control in source is what Error Prone's UnicodeDirectionalityCharacters
        // forbids.
        return Character.isISOControl(cp)
                || cp == 0x2028 || cp == 0x2029
                || cp == 0x200E || cp == 0x200F || cp == 0x061C
                || cp >= 0x202A && cp <= 0x202E
                || cp >= 0x2066 && cp <= 0x2069;
    }
}
