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
     * @param version the document's {@code metadataVersion}
     * @param inputs  the tables this stage reads (its {@code input}/{@code right}/{@code inputs[]})
     * @param err     the error sink
     */
    static void check(final JsonNode op, final String opName, final String base,
            final String version, final Set<String> inputs, final BiConsumer<String, String> err) {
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
        if (op.path("paramMap").isMissingNode() || op.path("paramMap").isNull()) {
            return;
        }
        if (!fenced) {
            err.accept(base + "/paramMap", "a stage 'paramMap' requires metadataVersion 1.17 or"
                    + " later (document declares " + version + ")");
            return;
        }
        // The one rule about a map a document can decide alone: it keys an input this stage reads.
        // A map for a table the stage does not touch scopes nothing, and reads as if it does.
        ParamMap.parse(op, base, err).keySet().stream()
                .filter(input -> !inputs.contains(input))
                .forEach(input -> err.accept(base + "/paramMap/" + input, "this stage does not read '"
                        + input + "' — a paramMap keys an input of its own stage " + inputs));
    }
}
