package com.soliscode.webui.metadata;

import java.util.List;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A hierarchy table view may not be scoped by params (#324, metadataVersion 1.27).
 *
 * <p>A tree view's membership is its parent/child closure, not a predicate, so it cannot carry a
 * scope. SUBSCRIBE already refuses both ways a scope can reach one ({@code ResumableSession}): a
 * filter clause, which is how a view param on a non-source column travels, and any table that
 * declares params, whether or not the view supplies one. Publishing such a view is a document that
 * says statically it cannot be served, so publish says so.
 *
 * <p>Its own class for the reason {@link ViewParams} and {@link HiddenColumns} are: {@code
 * MetadataValidator} is at its line cap.
 */
final class HierarchyViews {

    /** The minor from which publish refuses a scoped hierarchy view. */
    private static final int MINOR = 27;

    private HierarchyViews() {
    }

    /**
     * @param view        the view node
     * @param base        its JSON-pointer base, for error paths
     * @param tableParams the params the view's bound table declares (empty when it declares none)
     * @param version     the document's metadataVersion
     * @param err         the error sink (path, message)
     */
    static void check(final JsonNode view, final String base,
            final List<TableParams.Declared> tableParams, final String version,
            final BiConsumer<String, String> err) {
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
