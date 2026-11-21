/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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

    /** How much of a client-influenced value a log line carries, unless the site has a reason for other. */
    static final int LOG_LIMIT = 200;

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
                return out.append("…[+").append(rest).append(" code points]").toString();
            }
            final int cp = raw.codePointAt(index);
            if (cp == '\\' || cp == '"') {
                out.append('\\').appendCodePoint(cp);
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

    /**
     * By Unicode CATEGORY, not by a list: a list is exactly what the next unlisted character gets
     * past. CONTROL is every ISO control (CR, LF, NEL, ESC and so ANSI sequences); FORMAT is every
     * invisible formatting character — the bidi controls, zero-width spaces and joiners, the BOM, soft
     * hyphen, tag characters; SURROGATE is a lone half of a pair, which a JSON log encoder may turn
     * into invalid UTF-8; and the line and paragraph separators split a line in many viewers.
     */
    private static boolean mustEscape(final int cp) {
        return switch (Character.getType(cp)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.LINE_SEPARATOR,
                    Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        };
    }
}
