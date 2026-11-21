/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.io.Serial;

/**
 * Thrown for any un-parseable action-expression source; carries the character offset for diagnostics.
 *
 * <p>The position is a UTF-16 code-unit offset, matching JavaScript string indexing, so a position
 * reported here refers to the same character the client's {@code ExprParseError} would report.
 *
 * <p>Error <em>wording</em> is deliberately NOT part of the cross-language contract — the shared
 * fixture pins accept/reject parity only, so diagnostics can improve on either side independently.
 */
public class ExprParseException extends RuntimeException {

    /** Serialization version of this exception's serialized form. */
    @Serial
    private static final long serialVersionUID = 1L;

    /** The UTF-16 code-unit offset into the source at which parsing stopped. */
    private final int position;

    /**
     * Creates the exception; its message is {@code "expression parse error at <pos>: <message>"}.
     *
     * @param message what was wrong at {@code pos}, for a human reader (not part of the contract)
     * @param pos the UTF-16 code-unit offset into the source at which parsing stopped
     */
    public ExprParseException(final String message, final int pos) {
        super("expression parse error at " + pos + ": " + message);
        this.position = pos;
    }

    /**
     * The UTF-16 character offset at which the source stopped parsing.
     *
     * @return the zero-based UTF-16 code-unit offset into the source
     */
    public int position() {
        return position;
    }
}
