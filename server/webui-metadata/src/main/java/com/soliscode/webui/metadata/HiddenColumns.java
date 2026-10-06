package com.soliscode.webui.metadata;

import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Publish-time validation of a view column's {@code hidden} flag (#230, metadataVersion 1.20).
 *
 * <p>A column may be declared {@code hidden: true} — listed in the column chooser, off until the user
 * asks for it. That is what makes "add a column" mean anything: the alternative, opening the chooser to
 * the table's whole schema, would offer columns with no declared title, format, width or editable
 * binding.
 *
 * <p><b>What is refused: a view whose declared columns are ALL hidden.</b> The grid already treats that
 * state as unreachable — its chooser disables the checkbox of the last visible column, so a user cannot
 * hide their way into a view with no header. But the chooser is anchored on a header cell, so a view
 * BORN with every column hidden has no header to right-click, no anchor, and no way back. This flag is
 * the only thing that can create that state, so the rule belongs with the flag.
 *
 * <p>The rule is evaluated here and not in the client for the reason the client cannot: a resolver sees
 * what is left after hiding, while publish sees the whole declared array at once. A guard that can only
 * count what survives cannot refuse the case where nothing does.
 *
 * <p><b>Fenced, because it makes a previously-valid document invalid.</b> Below 1.20 the client does not
 * read {@code hidden} at all, so such a document renders every column today; refusing it unconditionally
 * would break it on upgrade. From 1.20 the flag means something and the all-hidden case is refused.
 */
final class HiddenColumns {

    /** The metadata field name. */
    static final String FIELD = "hidden";

    /** {@code hidden}'s rule requires this metadataVersion. */
    private static final int MINOR = 20;

    private HiddenColumns() {
    }

    /**
     * Refuse a table view whose {@code config.columns} are every one of them hidden.
     *
     * @param view     the view node
     * @param base     the JSON pointer of {@code view}
     * @param version  the document's {@code metadataVersion}
     * @param err      the error sink
     */
    static void check(final JsonNode view, final String base, final String version,
            final BiConsumer<String, String> err) {
        if (MetadataVersions.below(version, 1, MINOR)) {
            return;
        }
        // Read from `config.columns`, where the interpreter reads them — `view.columns` finds nothing,
        // which is indistinguishable from a view that declares none (the same trap ColumnFormats and
        // SearchableColumns document).
        final JsonNode columns = view.path("config").path("columns");
        if (!columns.isArray() || columns.isEmpty()) {
            return;   // declares none: the view falls back to the live schema, so nothing is hidden
        }
        for (final JsonNode column : columns) {
            if (!column.path(FIELD).asBoolean(false)) {
                return;   // at least one column survives, which is all the rule asks
            }
        }
        err.accept(base + "/config/columns",
                "every declared column is " + FIELD + ": the view would render no header, and the "
                        + "column chooser is reached from one. Leave at least one column visible.");
    }
}
