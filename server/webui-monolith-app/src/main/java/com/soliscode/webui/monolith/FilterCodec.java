/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.view.FilterCompileException;
import com.soliscode.webui.view.FilterSpec;
import com.soliscode.webui.view.FilterSpec.Clause;
import com.soliscode.webui.view.FilterSpec.Op;

/**
 * Parses the {@code Subscribe.filter} / {@code SubscribeUpdate.filter} wire string — a structured user
 * filter as JSON (tables.md T8/T9) — into a {@link FilterSpec}. The grid is the only producer and the
 * server the only consumer, so this is the single place the JSON shape is defined:
 *
 * <pre>{@code {"v":1,"all":[{"col":"price","op":"gte","values":["100"]}, ...],"any":[ ... ]}}</pre>
 *
 * <p>{@code all} is the AND group (per-column user filters); the optional {@code any} is the OR group
 * (full-text search across searchable columns).
 *
 * A blank string is the empty filter. Anything malformed (bad JSON, unknown operator, non-string value,
 * unsupported version, oversized) is a client error → {@link FilterCompileException}, which the session
 * maps to {@code SUBSCRIBE_REJECT {INVALID_FILTER}} (doc 08). The typed compile + schema validation then
 * happens in {@code RowFilters.compile}.
 */
final class FilterCodec {

    // FAIL_ON_TRAILING_TOKENS rejects "{...} garbage" / concatenated JSON rather than silently taking
    // the first value — every malformed input must be a clean INVALID_FILTER, not a partial accept.
    private static final ObjectMapper MAPPER =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    /** Raw-string guard before parsing; the structured caps (clauses/values) live in RowFilters. */
    private static final int MAX_JSON_LENGTH = 8192;

    private FilterCodec() {
    }

    static FilterSpec parse(final String json) {
        if (json == null || json.isBlank()) {
            return FilterSpec.none();
        }
        if (json.length() > MAX_JSON_LENGTH) {
            throw new FilterCompileException("filter too large");
        }
        final JsonNode root;
        try {
            root = MAPPER.readValue(json, JsonNode.class);
        } catch (final JacksonException e) {
            throw new FilterCompileException("malformed filter JSON");
        }
        if (root == null || !root.isObject()) {
            throw new FilterCompileException("filter must be a JSON object");
        }
        // Version is optional and defaults to 1 (forward-compat); only an explicit non-1 value is rejected.
        final JsonNode version = root.get("v");
        if (version != null && (!version.isInt() || version.asInt() != 1)) {
            throw new FilterCompileException("unsupported filter version");
        }
        return new FilterSpec(clauses(root, "all", true), clauses(root, "any", false));
    }

    /** Parses a clause array; {@code required} ⇒ it must be present (the AND group), else absent ⇒ empty. */
    private static List<Clause> clauses(final JsonNode root, final String field, final boolean required) {
        final JsonNode array = root.get(field);
        if (array == null) {
            // Field absent: the AND group is mandatory; the OR group simply defaults to empty.
            if (required) {
                throw new FilterCompileException("filter requires an '" + field + "' array");
            }
            return List.of();
        }
        // Present but not an array — including an explicit JSON null — is malformed input, not "absent".
        if (!array.isArray()) {
            throw new FilterCompileException("filter '" + field + "' must be an array");
        }
        final List<Clause> clauses = new ArrayList<>();
        for (final JsonNode node : array) {
            clauses.add(clause(node));
        }
        return clauses;
    }

    private static Clause clause(final JsonNode node) {
        if (!node.isObject()) {
            throw new FilterCompileException("filter clause must be an object");
        }
        final String column = requireText(node, "col");
        final Op op = operator(requireText(node, "op"));
        final JsonNode values = node.get("values");
        if (values == null || !values.isArray()) {
            throw new FilterCompileException("filter clause requires a 'values' array");
        }
        final List<String> parsed = new ArrayList<>();
        for (final JsonNode value : values) {
            if (!value.isTextual()) {
                throw new FilterCompileException("filter value must be a string");
            }
            parsed.add(value.asText());
        }
        return new Clause(column, op, parsed);
    }

    private static String requireText(final JsonNode node, final String field) {
        final JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isEmpty()) {
            throw new FilterCompileException("filter clause missing '" + field + "'");
        }
        return value.asText();
    }

    private static Op operator(final String name) {
        try {
            return Op.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new FilterCompileException("unknown filter operator: " + name);
        }
    }
}
