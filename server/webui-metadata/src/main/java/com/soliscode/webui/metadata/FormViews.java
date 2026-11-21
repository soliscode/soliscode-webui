/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

/**
 * A form view's metadataVersion 1.34 config (ADR-0055 D5-D7): {@code config.layout}, {@code config.onSuccess},
 * and a form that edits one row ({@code table}, view {@code params} and {@code config.load}). The view
 * {@code params} themselves are {@link ViewParams}'s, under the record view's one-row rules.
 *
 * <p>Its own class for the reason {@link ViewParams} is: {@code MetadataValidator} is near its line cap.
 */
final class FormViews {

    /** The first metadataVersion that reads any of these keys. */
    private static final int FORMS_MINOR = 34;
    private static final Set<String> ON_SUCCESS = Set.of("keep", "reset", "close");
    private static final Set<String> SECTION_KEYS = Set.of("title", "columns", "fields");
    private static final int MAX_COLUMNS = 4;

    private FormViews() { }

    /**
     * What these rules need of the form's command: its params, by id, in declaration order.
     *
     * @param command the {@code commands[]} entry the form names, or null when it is unknown (reported elsewhere)
     * @return the params by id, in declaration order; empty for an unknown command
     */
    static Map<String, JsonNode> paramsOf(final @Nullable JsonNode command) {
        final Map<String, JsonNode> out = new LinkedHashMap<>();
        if (command != null) {
            for (final JsonNode param : command.path("params")) {
                out.putIfAbsent(param.path("id").asText(""), param);
            }
        }
        return out;
    }

    /**
     * Validate a form view's 1.34 config.
     *
     * @param view the form view
     * @param base its JSON pointer
     * @param version the document's metadataVersion
     * @param onlyView whether the view is its panel's only view (a bare {@code view}, or a one-leaf layout)
     * @param command the command the form names, or null when unknown
     * @param tableColumns column id to type, per table; a null entry is a virtual or unknown table
     * @param tableKeys the declared key columns, per table
     * @param err the error sink
     */
    static void check(final JsonNode view, final String base, final String version, final boolean onlyView,
            final @Nullable JsonNode command, final Map<String, Map<String, String>> tableColumns,
            final Map<String, List<String>> tableKeys, final BiConsumer<String, String> err) {
        final JsonNode config = view.path("config");
        final boolean below = MetadataVersions.below(version, 1, FORMS_MINOR);
        for (final String key : List.of("layout", "onSuccess", "load")) {
            if (below && present(config.get(key))) {
                err.accept(base + "/config/" + key, "a form's '" + key + "' requires metadataVersion 1.34 or later");
            }
        }
        if (below) {
            return;
        }
        final Map<String, JsonNode> params = paramsOf(command);
        if (present(config.get("layout")) && command != null) {
            layout(config.get("layout"), base + "/config/layout", params, err);
        }
        onSuccess(config.get("onSuccess"), base + "/config/onSuccess", onlyView, err);
        rowEdit(view, base, params, command != null, tableColumns, tableKeys, err);
    }

    private static boolean present(final @Nullable JsonNode node) {
        return node != null && !node.isNull();
    }

    private static void onSuccess(final @Nullable JsonNode value, final String path, final boolean onlyView,
            final BiConsumer<String, String> err) {
        if (value == null || value.isNull()) {
            return;
        }
        if (!value.isTextual() || !ON_SUCCESS.contains(value.asText())) {
            err.accept(path, "a form's 'onSuccess' must be 'keep', 'reset' or 'close'");
        } else if ("close".equals(value.asText()) && !onlyView) {
            err.accept(path, "a form's 'onSuccess: close' closes the panel, so it requires the form to be its "
                    + "panel's only view");
        }
    }

    // ---- D5: sections and columns -----------------------------------------------------------------

    private static void layout(final JsonNode layout, final String path, final Map<String, JsonNode> params,
            final BiConsumer<String, String> err) {
        final JsonNode sections = layout.path("sections");
        if (!layout.isObject() || layout.size() != 1 || !sections.isArray() || sections.isEmpty()) {
            err.accept(path, "a form's 'layout' must be { \"sections\": [ … ] } with at least one section");
            return;
        }
        final Set<String> placed = new HashSet<>();
        for (int i = 0; i < sections.size(); i++) {
            section(sections.get(i), path + "/sections/" + i, params, placed, err);
        }
        final List<String> missing = new ArrayList<>(params.keySet());
        missing.removeAll(placed);
        if (!missing.isEmpty()) {
            err.accept(path, "a form's 'layout' must place every param of its command; not placed: " + missing);
        }
    }

    private static void section(final JsonNode section, final String path, final Map<String, JsonNode> params,
            final Set<String> placed, final BiConsumer<String, String> err) {
        if (!section.isObject()) {
            err.accept(path, "a layout section must be an object");
            return;
        }
        sectionShape(section, path, err);
        final JsonNode fields = section.path("fields");
        if (!fields.isArray() || fields.isEmpty()) {
            err.accept(path + "/fields", "a layout section requires a non-empty 'fields' array of param ids");
            return;
        }
        for (int j = 0; j < fields.size(); j++) {
            final JsonNode field = fields.get(j);
            final String fpath = path + "/fields/" + j;
            if (!field.isTextual() || !params.containsKey(field.asText())) {
                err.accept(fpath, "a layout field must name a param of the form's command: " + field);
            } else if (!placed.add(field.asText())) {
                err.accept(fpath, "a layout places param '" + field.asText() + "' twice");
            }
        }
    }

    /** A section's keys, {@code title} and {@code columns}. */
    private static void sectionShape(final JsonNode section, final String path, final BiConsumer<String, String> err) {
        section.fieldNames().forEachRemaining(key -> {
            if (!SECTION_KEYS.contains(key)) {
                err.accept(path + "/" + key, "unknown layout section key: " + key);
            }
        });
        if (present(section.get("title")) && !section.get("title").isTextual()) {
            err.accept(path + "/title", "a layout section's 'title' must be a string");
        }
        final JsonNode columns = section.get("columns");
        if (present(columns) && (!columns.isInt() || columns.asInt() < 1 || columns.asInt() > MAX_COLUMNS)) {
            err.accept(path + "/columns", "a layout section's 'columns' must be an integer from 1 to " + MAX_COLUMNS);
        }
    }

    // ---- D7: a form that edits a row --------------------------------------------------------------

    private static void rowEdit(final JsonNode view, final String base, final Map<String, JsonNode> params,
            final boolean commandKnown, final Map<String, Map<String, String>> tableColumns,
            final Map<String, List<String>> tableKeys, final BiConsumer<String, String> err) {
        final boolean table = present(view.get("table"));
        final boolean viewParams = present(view.get("params"));
        final JsonNode load = view.path("config").get("load");
        final boolean hasLoad = present(load);
        if (!table && !viewParams && !hasLoad) {
            return;
        }
        if (!table || !viewParams || !hasLoad) {
            err.accept(base, "a form that edits a row declares 'table', 'params' and 'config.load' together");
            return;
        }
        if (!load.isObject() || load.isEmpty()) {
            err.accept(base + "/config/load", "a form's 'load' must be a non-empty object of param -> column");
            return;
        }
        if (!commandKnown) {
            return; // an unknown command is reported elsewhere; there are no params to map onto
        }
        final String tableId = view.path("table").asText("");
        final Map<String, String> columns = tableColumns.get(tableId);
        final Map<String, String> loadedFrom = new HashMap<>(); // column -> the param it loads
        for (final Map.Entry<String, JsonNode> entry : load.properties()) {
            loadEntry(entry.getKey(), entry.getValue(), base + "/config/load/" + entry.getKey(), params, columns,
                    loadedFrom, err);
        }
        // The identity rule holds on a virtual table too: its key is declared metadata (only its columns are
        // reconcile's to know), and a row-editing form without its whole identity could amend another row.
        identity(base + "/config/load", tableKeys.getOrDefault(tableId, List.of()), loadedFrom, params, err);
    }

    private static void loadEntry(final String param, final JsonNode column, final String path,
            final Map<String, JsonNode> params, final @Nullable Map<String, String> columns,
            final Map<String, String> loadedFrom, final BiConsumer<String, String> err) {
        final JsonNode declaration = params.get(param);
        if (declaration == null) {
            err.accept(path, "'load' names a param the form's command does not declare: " + param);
            return;
        }
        if (!column.isTextual() || column.asText().isEmpty()) {
            err.accept(path, "'load' maps param '" + param + "' to a column id");
            return;
        }
        final String paramType = declaration.path("type").asText("");
        if ("list".equals(paramType)) {
            err.accept(path, "a list param cannot be loaded from a column: " + param);
            return;
        }
        if (loadedFrom.putIfAbsent(column.asText(), param) != null) {
            err.accept(path, "'load' maps column '" + column.asText() + "' to two params");
            return;
        }
        if (columns == null) {
            return; // a virtual or unknown table: its columns are reconcile's to know
        }
        final String columnType = columns.get(column.asText());
        if (columnType == null) {
            err.accept(path, "'load' names a column the table does not declare: " + column.asText());
        } else if (!columnType.equals(paramType) && !("enum".equals(paramType) && "string".equals(columnType))) {
            err.accept(path, "'load' maps " + columnType + " column '" + column.asText() + "' to " + paramType
                    + " param '" + param + "'");
        }
    }

    /**
     * Every key column is loaded into a param, and each such param is {@code required: true} with no rule that
     * could hide it or make it optional (ADR-0055 D7): a submission always names the row the form shows.
     */
    private static void identity(final String path, final List<String> keys, final Map<String, String> loadedFrom,
            final Map<String, JsonNode> params, final BiConsumer<String, String> err) {
        for (final String key : keys) {
            final String param = loadedFrom.get(key);
            if (param == null) {
                err.accept(path, "'load' must map every key column of the table to a param; not mapped: " + key);
                continue;
            }
            final JsonNode declaration = params.getOrDefault(param, MissingNode.getInstance());
            if (!declaration.path("required").booleanValue() || present(declaration.get("visibleWhen"))
                    || present(declaration.get("requiredWhen"))) {
                err.accept(path, "param '" + param + "' is loaded from key column '" + key
                        + "', so it must be 'required: true' with no 'visibleWhen' or 'requiredWhen'");
            }
        }
    }
}
