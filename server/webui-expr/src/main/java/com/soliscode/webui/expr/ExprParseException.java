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

    @Serial
    private static final long serialVersionUID = 1L;

    private final int position;

    public ExprParseException(final String message, final int pos) {
        super("expression parse error at " + pos + ": " + message);
        this.position = pos;
    }

    /** The UTF-16 character offset at which the source stopped parsing. */
    public int position() {
        return position;
    }
}
