/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Map;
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
 * <p><b>A survivor is counted the way the CLIENT resolves one</b>, which is the whole of this rule's
 * difficulty. `resolveColumnModel` drops a configured ref that is not in the live schema, so counting
 * the raw array lets {@code [{ref: "sym", hidden: true}, {ref: "columnTheTableDropped"}]} publish and
 * then render nothing — the stale ref looked like the survivor and the client never shows it. So the
 * count is over refs the table actually declares.
 *
 * <p>And refusing requires that at least one ref RESOLVE: where NONE of them does, the client falls
 * back to the whole schema (the "configured nothing" path), so every column shows and there is nothing
 * to refuse. That is the difference between "this view hid everything it has" and "this view's column
 * list has gone entirely stale", and only the first is this rule's business.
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
     * Refuse a table view whose resolvable {@code config.columns} are every one of them hidden.
     *
     * @param view          the view node
     * @param base          the JSON pointer of {@code view}
     * @param tableColumns  table id → (column id → declared type); absent for a virtual table
     * @param version       the document's {@code metadataVersion}
     * @param err           the error sink
     */
    static void check(final JsonNode view, final String base,
            final Map<String, Map<String, String>> tableColumns,
            final String version, final BiConsumer<String, String> err) {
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
        final Map<String, String> schema = tableColumns.get(view.path("table").asText(""));
        if (schema == null) {
            return;   // virtual table: the output schema is derived, so what resolves is not knowable
        }
        int resolvable = 0;
        for (final JsonNode column : columns) {
            if (!schema.containsKey(column.path("ref").asText(""))) {
                continue;   // the client drops this one, so it is not a survivor and not a column
            }
            resolvable++;
            if (!column.path(FIELD).asBoolean(false)) {
                return;   // at least one column survives, which is all the rule asks
            }
        }
        if (resolvable == 0) {
            return;   // nothing resolves: the client shows the whole schema, so nothing is hidden
        }
        err.accept(base + "/config/columns",
                "every declared column is " + FIELD + ": the view would render no header, and the "
                        + "column chooser is reached from one. Leave at least one column visible.");
    }
}
