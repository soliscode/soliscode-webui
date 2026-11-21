/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import com.soliscode.webui.transport.spi.TableScope;

/**
 * A {@link TableScope} rendered for a log line, for every log site in this module that names one: its
 * params are the client's (#267 — {@code SourceRuntime} logged them raw at WARNING with a stack while
 * {@code DefaultPluginHost} filtered them; one helper, so the two cannot differ again).
 *
 * <p>Not the monolith's {@code UntrustedText}, which this module cannot see: that one ESCAPES, this one
 * replaces with a space. Both keep a line one line; see doc 09 §Server-side hardening.
 */
final class ScopeText {

    /** How much of a client-supplied scope reaches a log line. */
    private static final int MAX_LOGGED_PARAMS = 200;

    private ScopeText() {
    }

    /**
     * A scope rendered safely for a log line.
     *
     * <p>Its params are CLIENT-SUPPLIED and {@code TableScope.toString()} renders them verbatim, so an
     * unfiltered rendering lets a caller forge log lines — one of these is at WARNING. Stripping CR
     * and LF is not enough for that: {@code ESC} drives a terminal when an operator reads the file,
     * {@code \b} erases what precedes it, and NEL/LS/PS start a new line for several shippers and
     * viewers ({@code Scanner}'s own line pattern includes all three), and the bidi overrides and
     * isolates visually reorder a line without altering a byte of it. So every ISO control, both
     * separators and both bidi ranges go, and the cut is on a code-point boundary, not mid-surrogate.
     *
     * <p><strong>Partial by construction, and knowingly.</strong> The same client string reaches the
     * log unfiltered one layer down, because {@code FilesystemPlugin}'s {@code confine} embeds the
     * requested {@code dir} in the exception it logs. That is a legitimate diagnostic and is left
     * alone; this note exists so a reader who finds {@code forLog} does not conclude the path is
     * clean.
     */
    private static boolean unsafeInALogLine(final int cp) {
        return Character.isISOControl(cp)                  // C0, DEL and C1 — CR, LF, TAB, ESC, NUL, BS
                || cp == 0x2028 || cp == 0x2029            // LS and PS, which several readers split on
                || (cp >= 0x202A && cp <= 0x202E)          // bidi embedding/override — "Trojan Source"
                || (cp >= 0x2066 && cp <= 0x2069);         // bidi isolates, same family
    }

    static String forLog(final TableScope scope) {
        final String rendered = scope.params().toString();
        final StringBuilder safe = new StringBuilder(Math.min(rendered.length(), MAX_LOGGED_PARAMS));
        rendered.codePoints().forEach(cp -> {
            if (safe.length() >= MAX_LOGGED_PARAMS) {
                return;
            }
            safe.appendCodePoint(unsafeInALogLine(cp) ? ' ' : cp);
        });
        return scope.tableId() + " " + safe + (rendered.length() > safe.length() ? "…" : "");
    }
}
