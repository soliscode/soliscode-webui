/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Publish rules for one pipeline STAGE that a document can decide on its own (ADR-0035 §5).
 *
 * <p>What a stage may say, not what it means: which members its op defines, and whether its
 * {@code paramMap} is well-formed and keys an input the stage actually reads. Which param, which
 * column, and what an input declares all need the compiled pipeline, so they stay at reconcile —
 * the split doc 07 already states for {@code union}'s key alignment and the aggregate functions.
 */
final class VirtualStages {

    /**
     * Every member each pipeline op may carry, checked from metadataVersion 1.17.
     *
     * <p>Not tidiness: {@code paramMap} is the first stage member whose ABSENCE is meaningful and
     * silent. A stage that meant to scope its input and wrote {@code paramMaps} publishes clean,
     * reconciles clean, and serves every scope's rows to every subscriber — narrowed only by the
     * per-subscription predicate at the very end. Nothing else about the document is wrong, so
     * nothing else can report it. The fence starts at 1.17 because an older document may carry
     * members this list has not heard of, and rejecting one retroactively would break it.
     */
    private static final Map<String, Set<String>> OP_MEMBERS = Map.of(
            "filter", Set.of("op", "input", "expr", "paramMap"),
            "project", Set.of("op", "input", "columns", "paramMap"),
            "derive", Set.of("op", "input", "columns", "paramMap"),
            "join", Set.of("op", "input", "right", "on", "select", "paramMap"),
            "aggregate", Set.of("op", "input", "groupBy", "aggregates", "paramMap"),
            "union", Set.of("op", "inputs", "paramMap"));

    private VirtualStages() {
    }

    /**
     * @param op      the stage node
     * @param opName  its declared {@code op}
     * @param base    its json path, for error messages
     * @param index   its position in the pipeline
     * @param version the document's {@code metadataVersion}
     * @param err     the error sink
     */
    static void check(final JsonNode op, final String opName, final String base, final int index,
            final String version, final BiConsumer<String, String> err) {
        final boolean fenced = !MetadataVersions.below(version, 1, 17);
        final Set<String> known = OP_MEMBERS.get(opName);
        if (fenced && known != null) {
            // The rule exists for ONE member, but is written for all of them: a fence around a
            // single name is a fence the next member has to remember to join.
            op.fieldNames().forEachRemaining(member -> {
                if (!known.contains(member)) {
                    err.accept(base + "/" + member, "a '" + opName + "' stage has no '" + member
                            + "' (known: " + new TreeSet<>(known) + ")");
                }
            });
        }
        if (index > 0 && !op.path("input").isMissingNode()) {
            // Reconcile throws "only the first pipeline stage may declare 'input'" — a stage past
            // the head reads the PIPELINE, not a table. Publish said nothing, so such a document
            // published clean and failed to load; and ParamMap.inputsOf reads `input` only at the
            // head, so a map keyed by a mid-pipeline one would be refused for a reason that reads
            // like the wrong one.
            err.accept(base + "/input", "only the first pipeline stage may declare 'input'");
        }
        if ("union".equals(opName) && index > 0) {
            // Reconcile has always required this (`union must be the head (first) pipeline stage`)
            // and publish never said it, so such a document published and then failed to load. It
            // is purely positional — exactly what a document can decide — and the scope rules now
            // lean on it: `inputs[]` is read only at the head, so a union anywhere else would have
            // its members unchecked.
            err.accept(base + "/op", "a 'union' must be the head (first) pipeline stage");
        }
        if (op.path("paramMap").isMissingNode() || op.path("paramMap").isNull()) {
            return;
        }
        if (!fenced) {
            err.accept(base + "/paramMap", "a stage 'paramMap' requires metadataVersion 1.17 or"
                    + " later (document declares " + version + ")");
            return;
        }
        // Shape and the one rule about a map a document can decide alone — that it keys an input
        // this stage reads — both from ParamMap, which reconcile calls with the same arguments.
        ParamMap.parse(op, index, base, err);
    }
}
