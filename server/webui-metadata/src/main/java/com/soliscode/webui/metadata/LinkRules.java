/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The publish rules for a view's panel-linking rules (ADR-0016 emits/consumes, ADR-0033's
 * {@code parameter} reaction).
 *
 * <p>Its own class for the reason {@link ChromePins}, {@link ActionControls} and {@link ViewParams}
 * are: {@code MetadataValidator} is at its 2000-line Checkstyle cap, and a cohesive group of rules is
 * what the cap exists to push out. This one had grown to ninety lines inside a nested class.
 */
final class LinkRules {

    private LinkRules() {
    }

    /**
     * Check one {@code emits}/{@code consumes} array.
     *
     * @param rules   the array node
     * @param table   the view's bound table id, for error messages
     * @param base    the array's JSON-pointer base
     * @param isEmit  true for {@code emits} (the field map's VALUE is the column), false for consumes
     * @param view    the owning view, which the reaction rules and param refs read
     * @param declaredContextTypes the app's {@code contextTypes[]}
     * @param columns column id → type for the bound table; null when virtual/unknown (no static schema)
     * @param knownReactions the accepted consume reactions
     * @param err     the error sink (path, message)
     */
    static void check(final JsonNode rules, final String table, final String base,
            final boolean isEmit, final JsonNode view, final Set<String> declaredContextTypes,
            final @Nullable Map<String, String> columns, final Set<String> knownReactions,
            final BiConsumer<String, String> err) {
        if (rules.isMissingNode() || rules.isNull()) {
            return;
        }
        if (!rules.isArray()) {
            err.accept(base, "must be an array");
            return;
        }
        for (int i = 0; i < rules.size(); i++) {
            checkRule(rules.get(i), table, base + "/" + i, isEmit, view, declaredContextTypes, columns,
                    knownReactions, err);
        }
    }

    /** One linking rule: its context type, a consume's reaction, and its {@code fields} map. */
    private static void checkRule(final JsonNode rule, final String table, final String rbase,
            final boolean isEmit, final JsonNode view, final Set<String> declaredContextTypes,
            final @Nullable Map<String, String> columns, final Set<String> knownReactions,
            final BiConsumer<String, String> err) {
        final String type = rule.path("type").asText("");
        if (type.isEmpty()) {
            err.accept(rbase + "/type", "a linking rule requires a 'type'");
        } else if (!type.startsWith("fdc3.") && !declaredContextTypes.contains(type)) {
            err.accept(rbase + "/type", "unknown context type: " + type);
        }
        final String reaction = rule.path("reaction").asText("");
        if (!isEmit) {
            if (!knownReactions.contains(reaction)) {
                err.accept(rbase + "/reaction", "reaction must be one of " + knownReactions);
            }
            ViewParams.checkReaction(view, reaction, rbase, knownReactions, err);
        }
        final JsonNode fields = rule.path("fields");
        if (!fields.isObject() || fields.isEmpty()) {
            err.accept(rbase + "/fields", "a linking rule requires a non-empty 'fields' map");
            return;
        }
        // param ← context-path, not column ← context-path (see ViewParams.checkParamRef).
        final boolean toParams = !isEmit && ViewParams.PARAMETER_REACTION.equals(reaction);
        if (toParams) {
            ViewParams.checkParamCoverage(view, fields, rbase, err);
        }
        // emit maps context-path ← column (value is the column); consume maps column ←
        // context-path (key is the column).
        for (final Map.Entry<String, JsonNode> entry : fields.properties()) {
            checkMapping(entry.getKey(), entry.getValue().asText(""), table, rbase, isEmit, toParams, view,
                    columns, err);
        }
    }

    /** One {@code fields} entry, {@code key → value}: both usable, and the column (or param) it names known. */
    private static void checkMapping(final String key, final String value, final String table, final String rbase,
            final boolean isEmit, final boolean toParams, final JsonNode view,
            final @Nullable Map<String, String> columns, final BiConsumer<String, String> err) {
        // Reject an unusable KEY (#76), the sibling of the empty-VALUE check below. For EMIT the
        // key is a context PATH fed to setPath, which no-ops it when no dotted segment is
        // non-empty ("", ".", ".."), silently dropping the field from the broadcast context. For
        // CONSUME the key is a COLUMN; an empty one is only caught below for a STATIC table (as
        // "column not found") and slips through for a virtual one, where it would become an
        // empty filter/column target rather than being dropped — reject it either way.
        if (isEmit ? isEmptyContextPath(key) : key.isEmpty()) {
            err.accept(rbase + "/fields", isEmit
                    ? "an emit context-path key must have a non-empty segment"
                    : "a consume column key must be a non-empty string");
            return;
        }
        // Reject an empty mapping value — the client's lenient parse drops such an entry, so
        // accepting it here would let a server-valid doc be silently altered at runtime.
        if (value.isEmpty()) {
            err.accept(rbase + "/fields",
                    "the mapping for '" + key + "' must be a non-empty string");
            return;
        }
        if (toParams) {
            ViewParams.checkParamRef(view, key, rbase, err);
            return;
        }
        // null columns ⇒ the table is virtual or unknown (no static schema) — skip existence.
        final String column = isEmit ? value : key;
        if (columns != null && !columns.containsKey(column)) {
            err.accept(rbase + "/fields",
                    "column '" + column + "' not found on table '" + table + "'");
        }
    }

    /**
     * Whether an emit field-map KEY (a context path) would no-op in the client's {@code setPath}, which
     * splits on {@code '.'} and drops empty segments — so {@code ""}, {@code "."}, {@code ".."} all
     * resolve to no path. Mirrors {@code path.split('.').filter(p => p !== '')} being empty.
     */
    private static boolean isEmptyContextPath(final String key) {
        for (final String segment : key.split("\\.", -1)) {
            if (!segment.isEmpty()) {
                return false;
            }
        }
        return true;
    }
}
