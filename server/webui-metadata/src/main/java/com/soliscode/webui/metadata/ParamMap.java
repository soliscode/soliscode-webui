package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The SYNTAX of a pipeline stage's {@code paramMap} (ADR-0035 §5) — and only the syntax.
 *
 * <p>It lives in this module because a virtual table passes through two gates in two modules:
 * publish decides what a document may SAY, reconcile decides what it can MEAN (doc 07). The two
 * have drifted before — {@code union} was reconcilable and unpublishable for its entire life
 * (#138) — so the rule about what a {@code paramMap} <em>is</em> has one implementation, called by
 * both, and the rules about what it <em>means</em> (which param, which column, which input declares
 * what) stay with the compiled pipeline, which only reconcile has.
 *
 * <p>Nothing here knows a runtime type. A literal is kept as the JSON node it arrived as, because
 * the carrier it must end up in is decided by the DECLARED TYPE of the param it is being supplied
 * to — a `decimal` param handed {@code 1.5} needs a BigDecimal, and a Double would compare unequal
 * to every row forever. That target is not visible from here.
 */
public final class ParamMap {

    /** The only members a {@code paramMap} value may carry: exactly one of them, and nothing else. */
    private static final Set<String> VALUE_MEMBERS = Set.of("ref", "literal");

    private ParamMap() {
    }

    /**
     * One value a {@code paramMap} supplies to an input's param: exactly one of these is set.
     *
     * @param ref     the id of a param of the table DECLARING the map, or null
     * @param literal the value as written, un-coerced, or null
     */
    public record Supplied(String ref, JsonNode literal) {
    }

    /**
     * Read and shape-check one stage's {@code paramMap}. Errors go to {@code err} as
     * (path, message); what parsed is returned regardless, so one bad value does not hide the rest.
     *
     * @param stage the pipeline stage node
     * @param base  the stage's json path, for error messages
     * @param err   the error sink
     * @return input table id → (that input's param id → the value supplied)
     */
    public static Map<String, Map<String, Supplied>> parse(final JsonNode stage, final String base,
            final BiConsumer<String, String> err) {
        final Map<String, Map<String, Supplied>> byInput = new LinkedHashMap<>();
        final JsonNode map = stage.path("paramMap");
        if (map.isMissingNode() || map.isNull()) {
            return byInput;
        }
        if (!map.isObject()) {
            err.accept(base + "/paramMap", "paramMap is an object keyed by input table id");
            return byInput;
        }
        map.properties().forEach(input -> {
            final Map<String, Supplied> params = new LinkedHashMap<>();
            final String inputBase = base + "/paramMap/" + input.getKey();
            if (!input.getValue().isObject()) {
                err.accept(inputBase, "a paramMap entry is an object keyed by that input's param id");
                return;
            }
            input.getValue().properties().forEach(param -> {
                final Supplied supplied = value(param.getValue(), inputBase + "/" + param.getKey(), err);
                if (supplied != null) {
                    params.put(param.getKey(), supplied);
                }
            });
            byInput.put(input.getKey(), params);
        });
        return byInput;
    }

    /**
     * One {@code {"ref": …}} or {@code {"literal": …}}, strictly.
     *
     * <p>Strictly, because each way of being lax fails silently. A bare string was the first draft's
     * syntax ({@code "$dir"}) and is refused rather than guessed at: literals are permitted, so
     * {@code $dir} is both a plausible reference and a plausible value. An unknown member is a typo
     * that would leave the value meaning nothing. And a value carrying BOTH is a document that
     * disagrees with itself — picking one would serve a scope the author did not write.
     */
    private static Supplied value(final JsonNode node, final String base,
            final BiConsumer<String, String> err) {
        if (!node.isObject()) {
            err.accept(base, "a paramMap value is {\"ref\": \"<param>\"} or {\"literal\": <scalar>}");
            return null;
        }
        final List<String> members = new ArrayList<>();
        node.fieldNames().forEachRemaining(members::add);
        final List<String> unknown = members.stream().filter(m -> !VALUE_MEMBERS.contains(m)).toList();
        if (!unknown.isEmpty()) {
            err.accept(base, "a paramMap value carries only 'ref' or 'literal': " + unknown);
            return null;
        }
        if (members.size() != 1) {
            err.accept(base, "a paramMap value is a 'ref' or a 'literal', not "
                    + (members.isEmpty() ? "neither" : "both"));
            return null;
        }
        if (members.contains("ref")) {
            final JsonNode ref = node.get("ref");
            if (!ref.isTextual() || ref.asText().isBlank()) {
                err.accept(base + "/ref", "a 'ref' names a param of this table: " + ref);
                return null;
            }
            return new Supplied(ref.asText(), null);
        }
        final JsonNode literal = node.get("literal");
        // A scope is a tuple of scalars — a param's type is a column's type. An object or an array
        // has no carrier to become, and `asText` would quietly turn one into "".
        if (!literal.isValueNode() || literal.isNull()) {
            err.accept(base + "/literal", "a 'literal' is a scalar: " + literal);
            return null;
        }
        return new Supplied(null, literal);
    }
}
