/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A hierarchy table view may not be scoped by params (#324, metadataVersion 1.27), and its
 * {@code parentKey} must name a column of its source table (#325, 1.28).
 *
 * <p>A tree view's membership is its parent/child closure, not a predicate, so it cannot carry a
 * scope. SUBSCRIBE already refuses both ways a scope can reach one ({@code ResumableSession}): a
 * filter clause, which is how a view param on a non-source column travels, and any table that
 * declares params, whether or not the view supplies one. Publishing such a view is a document that
 * says statically it cannot be served, so publish says so.
 *
 * <p>SUBSCRIBE also refuses a {@code parent_key} that is not a column of the served schema
 * ({@code ResumableSession}, INVALID_HIERARCHY). A source table is served with exactly its declared
 * {@code columns} ({@code ServedSourceTables.columns}), so publish can check the name against them,
 * exactly (no trimming or case folding, as {@code ColumnSchemas.isColumn} compares). A virtual
 * table's output schema is derived and belongs to pipeline reconcile, so its parentKey is left alone
 * here, as {@link SearchableColumns} leaves its flags.
 *
 * <p>Its own class for the reason {@link ViewParams} and {@link HiddenColumns} are: {@code
 * MetadataValidator} is at its line cap.
 */
final class HierarchyViews {

    /** The minor from which publish refuses a scoped hierarchy view. */
    private static final int MINOR = 27;

    /** The minor from which publish refuses a parentKey naming no column of a source table. */
    private static final int COLUMN_MINOR = 28;

    private HierarchyViews() {
    }

    /**
     * @param view        the view node
     * @param base        its JSON-pointer base, for error paths
     * @param tableParams the params the view's bound table declares (empty when it declares none)
     * @param columns     the bound table's declared columns (id → type); null for a virtual or
     *                    unknown table, whose columns publish cannot see
     * @param version     the document's metadataVersion
     * @param err         the error sink (path, message)
     */
    static void check(final JsonNode view, final String base,
            final List<TableParams.Declared> tableParams, final @Nullable Map<String, String> columns,
            final String version, final BiConsumer<String, String> err) {
        if (!"table".equals(view.path("type").asText(""))
                || MetadataVersions.below(version, 1, MINOR)) {
            return;
        }
        // The client sends a parent key only when it is a non-empty string, so that is what makes a
        // view a tree; a blank or non-string one names none, and the rule must not fire on it.
        final JsonNode parentKey = view.path("config").path("hierarchy").path("parentKey");
        if (!parentKey.isTextual() || parentKey.asText().isEmpty()) {
            return;
        }
        final String path = base + "/config/hierarchy";
        if (columns != null && !columns.containsKey(parentKey.asText())
                && !MetadataVersions.below(version, 1, COLUMN_MINOR)) {
            err.accept(path + "/parentKey", "hierarchy parentKey '" + parentKey.asText()
                    + "' is not a column of table '" + view.path("table").asText("")
                    + "', so every subscribe would be refused (name one of its columns)");
        }
        final JsonNode params = view.path("params");
        if (params.isObject() && !params.isEmpty()) {
            err.accept(path, "a hierarchy view cannot be scoped: a tree's membership is its"
                    + " parent/child closure, so the view's params could not be applied (drop"
                    + " config.hierarchy or the view's params)");
        }
        if (!tableParams.isEmpty()) {
            err.accept(path, "a hierarchy view cannot be scoped: its table '"
                    + view.path("table").asText("") + "' declares params, which a tree cannot"
                    + " apply, so every subscribe would be refused (bind a table without params)");
        }
    }
}
