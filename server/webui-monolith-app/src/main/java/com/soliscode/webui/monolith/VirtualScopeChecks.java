package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.metadata.ParamMap.Supplied;

/**
 * The rules that make a scope safe to carry down a pipeline (ADR-0035 §5, slice 5a).
 *
 * <p>Checked at RECONCILE and not at publish, because every one of them needs the compiled pipeline:
 * which columns a stage emits, what key it produces, what an input's params are. Publish sees a
 * document; only this sees what the document means.
 *
 * <p>They exist because one virtual table instance serves every demanded scope — the inputs' stores
 * hold every scope at once, and a subscription's predicate narrows at the very end. Everything
 * between the tap and that predicate is a chance for two scopes to become one, and each rule below
 * closes one:
 *
 * <ul>
 *   <li>a param's column survives every stage and stays in the key (§3's invariant, transitively):
 *       an aggregate that drops it folds one user's directory into another's total, and a project
 *       that drops it leaves the predicate downstream nothing to filter on;</li>
 *   <li>a join equates the columns carrying the SAME param on both sides, or one scope's left rows
 *       enrich from another scope's right rows — no error, just wrong data;</li>
 *   <li>a mapping never weakens provenance, at every boundary it crosses;</li>
 *   <li>an input's required param is supplied by something.</li>
 * </ul>
 */
final class VirtualScopeChecks {

    private VirtualScopeChecks() {
    }

    /**
     * Check one virtual table's scope handling. Returns the reasons it is unserveable, empty if none.
     *
     * @param id        the virtual table
     * @param node      its declaration
     * @param params    its own declared params
     * @param stages    per pipeline stage, the parsed paramMap (index-aligned with the pipeline)
     * @param paramsOf  any table's declared params (source or virtual)
     * @param columnsOf a table's columns, for deciding which column carries a param on each side
     * @param outputKey the key this table's pipeline actually produces
     * @param outputColumns the columns its pipeline actually emits
     */
    static List<String> check(final String id, final JsonNode node, final List<ScopeParam> params,
            final List<VirtualScopes.StageMap> stages,
            final java.util.function.Function<String, List<ScopeParam>> paramsOf,
            final java.util.function.Function<String, Set<String>> columnsOf,
            final List<String> outputKey, final Set<String> outputColumns) {
        final List<String> errors = new ArrayList<>();
        final JsonNode pipeline = node.path("pipeline");

        // 1. This table's own params are §3's contract one level up: each names a column of its
        //    OUTPUT, and that column is a key column. It is what a subscription narrows on, so a
        //    param naming a column the pipeline does not emit is a table that cannot be scoped.
        for (final ScopeParam param : params) {
            if (!outputColumns.contains(param.column())) {
                errors.add(id + ": param '" + param.id() + "' names column '" + param.column()
                        + "', which this pipeline does not emit");
            } else if (!outputKey.contains(param.column())) {
                errors.add(id + ": param '" + param.id() + "' names column '" + param.column()
                        + "', which is not in the key — two scopes' rows would merge");
            }
        }

        // 2. Every input's REQUIRED param is supplied by something, and nothing maps a param an
        //    input does not declare (a typo that would otherwise vanish silently).
        for (int i = 0; i < stages.size(); i++) {
            final VirtualScopes.StageMap stage = stages.get(i);
            final JsonNode stageNode = pipeline.path(i);
            for (final String input : stageInputs(stageNode, i)) {
                // Wherever the map was declared: an author may put every input's mapping on the head
                // stage, which reads better for a pipeline whose inputs all come from one scope.
                final Map<String, Supplied> mapped = mappedFor(input, stages);
                final List<ScopeParam> declared = paramsOf.apply(input);
                final Set<String> declaredIds = new LinkedHashSet<>();
                for (final ScopeParam param : declared) {
                    declaredIds.add(param.id());
                    final Supplied supplied = mapped.get(param.id());
                    if (param.required() && supplied == null) {
                        errors.add(id + ": input '" + input + "' requires param '" + param.id()
                                + "', which nothing supplies");
                    }
                    if (supplied != null) {
                        checkProvenance(id, input, param, supplied, params, errors);
                        checkType(id, input, param, supplied, params, errors);
                    }
                }
                mapped.keySet().stream().filter(p -> !declaredIds.contains(p)).forEach(p ->
                        errors.add(id + ": input '" + input + "' declares no param '" + p + "'"));
            }
        }

        // 3. A `ref` names one of THIS table's params; anything else is a reference to nothing.
        final Set<String> ownIds = new LinkedHashSet<>();
        params.forEach(param -> ownIds.add(param.id()));
        for (final VirtualScopes.StageMap stage : stages) {
            stage.byInput().forEach((input, mapped) -> mapped.forEach((param, supplied) -> {
                if (supplied.ref() != null && !ownIds.contains(supplied.ref())) {
                    errors.add(id + ": paramMap for '" + input + "' references param '"
                            + supplied.ref() + "', which this table does not declare");
                }
            }));
        }

        // 4. A JOIN equates the columns carrying the same param on BOTH sides. Over the same logical
        //    param after translation, never over same-named columns: two sides scoped by DIFFERENT
        //    params have nothing to cross, and one param can reach the two sides under two names —
        //    which is the case a map exists for.
        // The LEFT of a join is the PIPELINE SO FAR — the head's inputs plus everything earlier joins
        // brought in — and it ACCUMULATES. Two narrower readings were wrong in turn: reading only
        // `pipeline[0].input` made the rule vanish after a `union` head (which names `inputs[]`),
        // and checking every join against the head alone missed the scope a previous join added. An
        // unscoped head is what exposes the second: `filter(dirs)` then `join(files)` then
        // `join(tags)` compares `tags` against `dirs`, which carries no param, so nothing is
        // compared and a `tags` row from another folder attaches on a shared `name`.
        final Set<String> leftInputs = new LinkedHashSet<>(headInputs(pipeline.path(0)));
        for (int i = 0; i < stages.size(); i++) {
            final JsonNode stageNode = pipeline.path(i);
            if (!"join".equals(stageNode.path("op").asText(""))) {
                continue;
            }
            // Each left input must equate independently: a union's members are schema-aligned, and
            // a right row crossing the join must be constrained against every scope already there.
            for (final String left : leftInputs) {
                checkJoin(id, stageNode, stages, left, mappedFor(left, stages), paramsOf, columnsOf,
                        errors);
            }
            // ...and only THEN does this join's right become part of the left for the next one.
            final String right = stageNode.path("right").asText("");
            if (!right.isEmpty()) {
                leftInputs.add(right);
            }
        }

        // 5. The same physical table twice at two scopes cannot be expressed: a paramMap keyed by
        //    input name cannot say which use it means. Refused by name rather than resolved by guess.
        checkNoDoubleUse(id, pipeline, stages, errors);
        return errors;
    }

    /**
     * The tables the head stage contributes to the LEFT of a later join: its `input`, or a union's
     * `inputs[]` — never a join's `right`.
     *
     * <p>Deliberately not {@link #stageInputs}, which includes the right because rule 2 must check
     * it. A head stage may itself be a join, and folding its right into the left side made the rule
     * compare a table with itself and demand {@code on} equate a column to itself — a refusal with
     * no defect behind it, which is as bad as a check that never fires.
     */
    private static Set<String> headInputs(final JsonNode head) {
        final Set<String> inputs = new LinkedHashSet<>();
        if ("union".equals(head.path("op").asText(""))) {
            head.path("inputs").forEach(n -> inputs.add(n.asText("")));
        } else {
            final String input = head.path("input").asText("");
            if (!input.isEmpty()) {
                inputs.add(input);
            }
        }
        inputs.remove("");
        return inputs;
    }

    /** The tables one stage reads: the head's input (or union inputs), plus a join's right side. */
    private static Set<String> stageInputs(final JsonNode stage, final int index) {
        final Set<String> inputs = new LinkedHashSet<>();
        if (index == 0) {
            if ("union".equals(stage.path("op").asText(""))) {
                stage.path("inputs").forEach(n -> inputs.add(n.asText("")));
            } else {
                final String input = stage.path("input").asText("");
                if (!input.isEmpty()) {
                    inputs.add(input);
                }
            }
        }
        if ("join".equals(stage.path("op").asText(""))) {
            final String right = stage.path("right").asText("");
            if (!right.isEmpty()) {
                inputs.add(right);
            }
        }
        return inputs;
    }

    private static void checkProvenance(final String id, final String input, final ScopeParam param,
            final Supplied supplied, final List<ScopeParam> ownParams, final List<String> errors) {
        // A mapping may never WEAKEN provenance. Translated demand does not pass back through the
        // source-side resolver, so a client-supplied value reaching a `principal` param would hand a
        // caller the entitlement §6 exists to protect — and checking only where a physical source is
        // reached would let a chain launder it one hop at a time.
        if (ScopeParam.PROVENANCE_PRINCIPAL.equals(param.provenance())) {
            if (supplied.literal() != null) {
                errors.add(id + ": input '" + input + "' param '" + param.id()
                        + "' takes its value from the session; a literal cannot supply it");
                return;
            }
            final boolean fromPrincipal = ownParams.stream()
                    .anyMatch(own -> own.id().equals(supplied.ref())
                            && ScopeParam.PROVENANCE_PRINCIPAL.equals(own.provenance()));
            if (!fromPrincipal) {
                errors.add(id + ": input '" + input + "' param '" + param.id()
                        + "' takes its value from the session, so only a 'principal' param may"
                        + " supply it — '" + supplied.ref() + "' is not one");
            }
        } else if ("literal".equals(param.provenance())) {
            errors.add(id + ": input '" + input + "' param '" + param.id()
                    + "' is fixed by its own declaration and cannot be mapped");
        }
    }

    /**
     * A join must equate the columns carrying the SAME param on both sides.
     *
     * <p>Over the same logical param after translation, never over same-named columns: two sides
     * scoped by DIFFERENT params have nothing to cross, and one param can reach the two sides under
     * two names — which is the case a map exists for. The LEFT is the pipeline so far, which carries
     * the head input's scope; a join at stage 2 has no `input` of its own.
     */
    private static void checkJoin(final String id, final JsonNode stage,
            final List<VirtualScopes.StageMap> allStages, final String left,
            final Map<String, Supplied> leftMapped,
            final java.util.function.Function<String, List<ScopeParam>> paramsOf,
            final java.util.function.Function<String, Set<String>> columnsOf, final List<String> errors) {
        final String right = stage.path("right").asText("");
        if (left.isEmpty() || right.isEmpty()) {
            return;
        }
        // `on` is an OBJECT of leftColumn -> rightColumn (the parser reads it that way), and it is
        // already multi-column — which is why this rule needs no change to the operator.
        final Set<String> equated = new LinkedHashSet<>();
        stage.path("on").properties().forEach(on ->
                equated.add(on.getKey() + "=" + on.getValue().asText("")));
        final Map<String, Supplied> rightMapped = mappedFor(right, allStages);
        for (final Map.Entry<String, Supplied> leftEntry : leftMapped.entrySet()) {
            final Supplied leftSupplied = leftEntry.getValue();
            if (leftSupplied.ref() == null) {
                continue; // a pinned side carries a constant, not a scope the other side can differ on
            }
            for (final Map.Entry<String, Supplied> rightEntry : rightMapped.entrySet()) {
                if (!leftSupplied.ref().equals(rightEntry.getValue().ref())) {
                    continue; // a different param of this table: nothing to cross
                }
                final String leftColumn = columnOf(paramsOf.apply(left), leftEntry.getKey());
                final String rightColumn = columnOf(paramsOf.apply(right), rightEntry.getKey());
                if (leftColumn == null || rightColumn == null) {
                    continue;
                }
                if (!equated.contains(leftColumn + "=" + rightColumn)) {
                    errors.add(id + ": join on '" + right + "' must equate '" + leftColumn + "' with '"
                            + rightColumn + "' — both carry param '" + leftSupplied.ref()
                            + "', and without it one scope's rows would enrich from another's");
                }
                if (!columnsOf.apply(left).contains(leftColumn)) {
                    errors.add(id + ": '" + left + "' does not emit '" + leftColumn + "'");
                }
            }
        }
    }

    /** One input's mapping, wherever in the pipeline it was declared. */
    private static Map<String, Supplied> mappedFor(final String input,
            final List<VirtualScopes.StageMap> stages) {
        final Map<String, Supplied> merged = new LinkedHashMap<>();
        stages.forEach(stage -> merged.putAll(stage.forInput(input)));
        return merged;
    }

    /**
     * A mapping must not change a value's TYPE, in either of the two ways it could.
     *
     * <p>Both failures are silent and identical from a panel: the scope is built, the demand is
     * placed, and no row ever equals it. A `ref` between params of different declared types is an
     * authoring error rather than a conversion — two columns carrying the same logical value across
     * a mapping are the same kind of value, or they were never the same value. A `literal` is
     * checked by COERCING it now: the coercion is the one the runtime would do, so a literal that
     * cannot survive it is refused here instead of producing an empty table later.
     */
    private static void checkType(final String id, final String input, final ScopeParam param,
            final Supplied supplied, final List<ScopeParam> ownParams, final List<String> errors) {
        if (supplied.ref() != null) {
            ownParams.stream().filter(own -> own.id().equals(supplied.ref())).findFirst()
                    .filter(own -> !own.type().equals(param.type()))
                    .ifPresent(own -> errors.add(id + ": input '" + input + "' param '" + param.id()
                            + "' is " + param.type() + ", but '" + own.id() + "' is " + own.type()
                            + " — a mapping carries a value, it does not convert one"));
            return;
        }
        if (coerceLiteral(param, supplied.literal()) == null) {
            errors.add(id + ": input '" + input + "' param '" + param.id() + "' is " + param.type()
                    + ", which its literal " + supplied.literal() + " is not");
        }
    }

    /**
     * The literal as the carrier its TARGET param declares, or null when it cannot be one.
     *
     * <p>The JSON KIND must match the declared type before coercion is asked, because
     * {@link ScopeParam#coerce} is deliberately lenient in the other direction: a client sends a
     * pid as the text "4821" and the param says int64, so coerce reads text. A document author does
     * not — they write {@code 4821}. Without the kind check, {@code {"literal": true}} for a string
     * param coerces to {@code "true"} and pins the scope to a value nobody wrote.
     *
     * <p>A {@code decimal} accepts the STRING form too, and an author who cares about scale should
     * use it: JSON's {@code 1.50} is parsed as a double and its trailing zero is gone before
     * anything here sees it.
     */
    static Object coerceLiteral(final ScopeParam param, final JsonNode literal) {
        if (literal == null) {
            return null;
        }
        final boolean kindMatches = switch (param.type()) {
            case "int64", "timestamp" -> literal.isIntegralNumber();
            case "float64" -> literal.isNumber();
            case "decimal" -> literal.isNumber() || literal.isTextual();
            case "bool" -> literal.isBoolean();
            default -> literal.isTextual();
        };
        if (!kindMatches) {
            return null;
        }
        final Object raw;
        if (literal.isIntegralNumber()) {
            raw = literal.asLong();
        } else if (literal.isFloatingPointNumber()) {
            raw = literal.decimalValue();
        } else if (literal.isBoolean()) {
            raw = literal.asBoolean();
        } else {
            raw = literal.asText("");
        }
        return param.coerce(raw);
    }

    private static String columnOf(final List<ScopeParam> params, final String paramId) {
        return params.stream().filter(p -> p.id().equals(paramId))
                .map(ScopeParam::column).findFirst().orElse(null);
    }

    private static void checkNoDoubleUse(final String id, final JsonNode pipeline,
            final List<VirtualScopes.StageMap> stages, final List<String> errors) {
        final Set<String> seen = new LinkedHashSet<>();
        final Set<String> scopedTwice = new LinkedHashSet<>();
        for (int i = 0; i < stages.size(); i++) {
            for (final String input : stageInputs(pipeline.path(i), i)) {
                if (!seen.add(input) && !stages.get(i).forInput(input).isEmpty()) {
                    scopedTwice.add(input);
                }
            }
        }
        scopedTwice.forEach(table -> errors.add(id + ": reads '" + table
                + "' more than once with a paramMap — a map keyed by input name cannot say which use"
                + " it means, so two scopes of one table in one pipeline are refused"));
    }
}
