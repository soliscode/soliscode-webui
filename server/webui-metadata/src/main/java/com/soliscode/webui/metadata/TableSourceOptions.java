/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Publish-time validation of a source table's {@code sourceOptions} (#217).
 *
 * <p>Its own class for the reason {@link TableFeed} and {@link TableParams} are: a cohesive group of new
 * rules is what {@code MetadataValidator}'s 2000-line cap pushes out, and every validator helper in this
 * package is shaped this way.
 *
 * <p><strong>Values must be JSON strings, and that is stricter than its neighbour.</strong>
 * {@code dataSources[].config} coerces — {@code 8080} becomes {@code "8080"}, a nested object becomes
 * {@code ""} — and gets no publish validation at all. Rejecting here is the better rule: a plugin reads
 * these by key and a silently coerced value is a configuration error that surfaces as a plugin failure
 * much later. The divergence is deliberate and doc 07 states it, so an operator who writes
 * {@code "maxPollRecords": 500} is told rather than surprised.
 *
 * <p><strong>Refused on a virtual table.</strong> A virtual table has no plugin to read options, and the
 * precedent for refusing rather than ignoring is two methods away: {@code params} "was read for a source
 * table and silently ignored on a virtual one", shipping a table that published clean and served nothing.
 * Note this makes {@code sourceOptions} stricter than {@code mode}/{@code refreshMs}, which remain
 * source-only and silently ignored on a virtual table — deliberate, not an oversight.
 */
final class TableSourceOptions {

    /** The metadata field name, shared with {@link DeclaredSourceOptions}. */
    static final String FIELD = "sourceOptions";

    /** {@code sourceOptions} requires this metadataVersion. */
    private static final int MINOR = 18;

    private TableSourceOptions() {
    }

    /** On a source table, where a plugin will read the options. */
    static void checkOnSource(final JsonNode table, final String base, final String version,
            final BiConsumer<String, String> err) {
        check(table, base, version, true, err);
    }

    /** On a virtual table, where the field is refused: there is no plugin to read it. */
    static void refuseOnVirtual(final JsonNode table, final String base, final String version,
            final BiConsumer<String, String> err) {
        check(table, base, version, false, err);
    }

    /**
     * Validate {@code sourceOptions} on a table, or its absence.
     *
     * <p>The fence is checked FIRST, so a pre-1.18 document gets one error about the version rather than
     * a second about where the field may appear — the version is the thing the author has to fix.
     *
     * @param allowed false for a virtual table, which has no plugin to read options
     */
    private static void check(final JsonNode table, final String base, final String version,
            final boolean allowed, final BiConsumer<String, String> err) {
        final JsonNode options = table.path(FIELD);
        if (options.isMissingNode() || options.isNull()) {
            return;
        }
        final String path = base + "/" + FIELD;
        if (MetadataVersions.below(version, 1, MINOR)) {
            err.accept(path, FIELD + " requires metadataVersion 1." + MINOR);
            return;
        }
        if (!allowed) {
            err.accept(path, FIELD + " is only valid on a source table; a virtual table has no plugin");
            return;
        }
        if (!options.isObject()) {
            err.accept(path, FIELD + " must be an object of string values");
            return;
        }
        options.fieldNames().forEachRemaining(name -> {
            if (name.isBlank()) {
                err.accept(path, FIELD + " keys must not be blank; a plugin could never ask for one");
            }
            final JsonNode value = options.path(name);
            if (!value.isTextual()) {
                err.accept(path + "/" + name,
                        "must be a string (a number, object, array or null is rejected rather than "
                                + "coerced; unlike dataSources[].config, see doc 07)");
            } else if (value.asText().isBlank()) {
                // The symmetric twin of the blank-key rule, and statically detectable where the ${ENV}
                // warning's case is not: BOTH bundled readers treat a blank value as MISSING
                // (requireTopic/requireQuery test isBlank), so such a table publishes clean, reconciles,
                // starts healthy and fails on the first subscribe -- the "publishes clean, serves
                // nothing" shape this class exists to prevent.
                err.accept(path + "/" + name,
                        "must not be blank; a plugin reads a blank option as a missing one, so the "
                                + "table would publish clean and fail on the first subscribe");
            }
        });
    }
}
