/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Publish-time validation of a view column's {@code searchable} flag (#223, metadataVersion 1.19).
 *
 * <p>Full search (tables.md T9) ORs a {@code contains} clause over the columns a table view marks
 * {@code searchable}. {@code contains} is a TEXT match, so the flag means nothing on a numeric,
 * boolean or timestamp column: the client drops such a column when it builds the clause set, and the
 * author is told nothing. Before #223 that only cost a query that matched less than expected. Now it
 * also decides whether the framework's Search control is OFFERED — a table whose only
 * {@code searchable} column is an {@code int64} would have advertised a search it cannot run — so the
 * mistake is worth refusing rather than absorbing.
 *
 * <p><b>Text is {@code string} and {@code enum}</b>, which is exactly the pair the client's filter-kind
 * map treats as text (STRING and ENUM). Written against the DECLARED vocabulary deliberately: the
 * client's own guard reads the same declared type, so publish and presentation cannot disagree about
 * which columns count. A rule enforced in two places with two vocabularies is a rule that will drift.
 *
 * <p><b>What this layer can and cannot see</b>, the same split {@link ColumnFormats} documents: a source
 * table declares every column's type or fails to publish, so a {@code searchable} on a source-backed
 * view column is fully checkable here. A virtual table's output schema is derived and belongs to
 * pipeline reconcile, so the flag is left alone there rather than refused — failing closed would reject
 * a search that works.
 *
 * <p><b>Fenced, because it makes a previously-valid document invalid.</b> A document with
 * {@code searchable} on a numeric column publishes today; refusing it unconditionally would break it on
 * upgrade. From 1.19 the author is told, and below it the client's guard still declines to offer the
 * control — so the behaviour is the same at every version and only the diagnostic is new.
 */
final class SearchableColumns {

    /** The metadata field name. */
    static final String FIELD = "searchable";

    /** {@code searchable}'s type rule requires this metadataVersion. */
    private static final int MINOR = 19;

    /** Declared column types a {@code contains} match is meaningful on. */
    private static final Set<String> TEXT_TYPES = Set.of("string", "enum");

    private SearchableColumns() {
    }

    /**
     * Check every {@code searchable} flag in a table view's {@code config.columns}.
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
        // Read from `config.columns`, where the interpreter reads them: a view's columns are a
        // presentation overlay inside `config`, and reading `view.columns` finds nothing — which is
        // indistinguishable from a document with no flags.
        final JsonNode columns = view.path("config").path("columns");
        if (!columns.isArray()) {
            return;
        }
        final Map<String, String> schema = tableColumns.get(view.path("table").asText(""));
        if (schema == null) {
            return;   // virtual table: the output schema is derived, so the type is not knowable here
        }
        for (int i = 0; i < columns.size(); i++) {
            final JsonNode column = columns.get(i);
            if (!column.path(FIELD).asBoolean(false)) {
                continue;
            }
            final String ref = column.path("ref").asText("");
            final String type = schema.get(ref);
            if (type == null) {
                continue;   // an unresolvable ref is the surrounding rule's error, not this one's
            }
            if (!TEXT_TYPES.contains(type)) {
                err.accept(base + "/config/columns/" + i + "/" + FIELD,
                        FIELD + " needs a text column: '" + ref + "' is declared " + type
                                + ", and full search matches with 'contains'. Text is "
                                + "string or enum.");
            }
        }
    }
}
