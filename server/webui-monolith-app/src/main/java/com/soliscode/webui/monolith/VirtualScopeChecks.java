/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.metadata.ParamMap;
import com.soliscode.webui.metadata.ParamMap.Supplied;
import com.soliscode.webui.metadata.ParamValues;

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
 *   <li>every param of an input is supplied by something — not only the required ones.</li>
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
     * @param outputKey the key this table's pipeline actually produces
     * @param outputSchema the columns its pipeline actually emits, with their types
     */
    static List<String> check(final String id, final JsonNode node, final List<ScopeParam> params,
            final List<VirtualScopes.StageMap> stages,
            final Function<String, List<ScopeParam>> paramsOf,
            final List<String> outputKey, final Map<String, FieldType> outputSchema) {
        final List<String> errors = new ArrayList<>();
        final JsonNode pipeline = node.path("pipeline");

        checkOwnParams(id, params, outputKey, outputSchema, errors);
        checkInputs(id, pipeline, params, stages, paramsOf, errors);
        checkRefs(id, params, stages, errors);

        // 4. What the pipeline CARRIES, walked in stage order.
        //
        //    The left of a join took four readings to state: not the head's `input` (a `union` head
        //    has none), not the head's inputs (an UNSCOPED head hides the scope a later join brings
        //    in), not the accumulated input TABLES (a join TRANSLATES, so after `on: {dir: folder}`
        //    the carrying column is the left's `dir`) — but a COLUMN per param, updated as the
        //    pipeline goes.
        //
        //    And updated by EVERY stage, not only by joins. A carrier computed once and then read at
        //    the end is a column NAME, and a name can be dropped and re-created: an `aggregate`
        //    grouped by `name` drops `dir`, a `derive` makes a new `dir` out of `name`, a second
        //    `aggregate` keys on that — and the declared column matches a fiction while the demand
        //    still goes out on the real `dir`. §5 says the aggregate case "needs no separate check,
        //    because the rule one level up refuses it"; that is only true of a carrier that is
        //    maintained, so the stages that can break it are checked where they break it.
        final Map<String, String> carrier = seedCarrier(id, pipeline, stages, paramsOf, errors);
        for (int i = 0; i < stages.size(); i++) {
            carryThrough(id, pipeline.path(i), i, stages, carrier, paramsOf, errors);
        }

        // 4c. ...and what it ends up carrying a param in must be the column the table DECLARED.
        //     Rule 1 is not this: it only asks that the declared column be emitted and keyed, which
        //     ANY key column satisfies — so `param folder → column name` over an input scoped by
        //     `dir` would send the demand out on `dir` while the predicate narrows on `name`.
        for (final ScopeParam param : params) {
            final String carried = carrier.get(param.id());
            if (carried == null) {
                errors.add(id + ": param '" + param.id() + "' is carried by no column the pipeline"
                        + " produces — a param says which data exists, so one no paramMap carries"
                        + " demands nothing and only filters a column");
            } else if (!carried.equals(param.column())) {
                errors.add(id + ": param '" + param.id() + "' is declared on column '"
                        + param.column() + "' but the pipeline carries it in '" + carried
                        + "' — the demand and the predicate would narrow on different columns");
            }
        }

        // 5. The same physical table twice at two scopes cannot be expressed: a paramMap keyed by
        //    input name cannot say which use it means. Refused by name rather than resolved by guess.
        checkNoDoubleUse(id, pipeline, stages, errors);
        return errors;
    }

    /** Rule 1: each of this table's own params names an emitted key column of its declared type. */
    private static void checkOwnParams(final String id, final List<ScopeParam> params,
            final List<String> outputKey, final Map<String, FieldType> outputSchema, final List<String> errors) {
        // 1. This table's own params are §3's contract one level up: each names a column of its
        //    OUTPUT, and that column is a key column. It is what a subscription narrows on, so a
        //    param naming a column the pipeline does not emit is a table that cannot be scoped.
        for (final ScopeParam param : params) {
            final FieldType columnType = outputSchema.get(param.column());
            if (columnType == null) {
                errors.add(id + ": param '" + param.id() + "' names column '" + param.column()
                        + "', which this pipeline does not emit");
            } else if (!declaredAs(columnType).equals(param.type())) {
                // Publish checks this for a SOURCE table against its declared columns; a virtual
                // table has no columns to check against until here. Its failure is the silent kind:
                // a Long scope never equals a String column, so the panel is empty forever — the
                // same shape as the decimal-carrier problem, one type away.
                errors.add(id + ": param '" + param.id() + "' is declared " + param.type()
                        + " but column '" + param.column() + "' is "
                        + declaredAs(columnType));
            } else if (!outputKey.contains(param.column())) {
                errors.add(id + ": param '" + param.id() + "' names column '" + param.column()
                        + "', which is not in the key — two scopes' rows would merge");
            }
        }
    }

    /** Rule 2, per stage and per input that stage reads. */
    private static void checkInputs(final String id, final JsonNode pipeline, final List<ScopeParam> params,
            final List<VirtualScopes.StageMap> stages, final Function<String, List<ScopeParam>> paramsOf,
            final List<String> errors) {
        // 2. Every input's REQUIRED param is supplied by something, and nothing maps a param an
        //    input does not declare (a typo that would otherwise vanish silently).
        for (int i = 0; i < stages.size(); i++) {
            final JsonNode stageNode = pipeline.path(i);
            for (final String input : stageInputs(stageNode, i)) {
                checkInput(id, input, params, stages, paramsOf, errors);
            }
        }
    }

    /**
     * Rule 2 for one input: each param it declares is supplied, and supplied soundly; and nothing maps a
     * param it does not declare.
     */
    private static void checkInput(final String id, final String input, final List<ScopeParam> params,
            final List<VirtualScopes.StageMap> stages, final Function<String, List<ScopeParam>> paramsOf,
            final List<String> errors) {
        // Wherever the map was declared: an author may put every input's mapping on the head
        // stage, which reads better for a pipeline whose inputs all come from one scope.
        final Map<String, Supplied> mapped = mappedFor(input, stages);
        final List<ScopeParam> declared = paramsOf.apply(input);
        final Set<String> declaredIds = new LinkedHashSet<>();
        for (final ScopeParam param : declared) {
            declaredIds.add(param.id());
            final Supplied supplied = mapped.get(param.id());
            if (supplied == null) {
                // EVERY param, not only the required ones. `required` is a property of the
                // DECLARATION, not of the value, and nothing implements the default §1
                // gestures at — no `default` member is parsed anywhere — so an unmapped
                // param does not mean "the source's default", it means the input is
                // demanded with NO scope. For a `principal` param that is every principal's
                // rows; for any other it is §3's "all files" fabrication. If a default ever
                // arrives, this is the rule that relaxes.
                errors.add(id + ": input '" + input + "' declares param '" + param.id()
                        + "', which nothing supplies — an unmapped param demands '" + input
                        + "' with no scope at all"
                        + ("literal".equals(param.provenance())
                                ? "; and a 'literal' param is filled from its declaration by"
                                        + " the SUBSCRIBE path only — translated demand does"
                                        + " not pass back through the resolver, so a pipeline"
                                        + " cannot read a table whose literal param it does"
                                        + " not supply"
                                : ""));
            }
            if (supplied != null) {
                checkProvenance(id, input, param, supplied, params, errors);
                checkType(id, input, param, supplied, params, errors);
                checkRequired(id, input, param, supplied, params, errors);
            }
        }
        mapped.keySet().stream().filter(p -> !declaredIds.contains(p)).forEach(p ->
                errors.add(id + ": input '" + input + "' declares no param '" + p + "'"));
    }

    /** Rule 3: a {@code ref} names one of THIS table's params. */
    private static void checkRefs(final String id, final List<ScopeParam> params,
            final List<VirtualScopes.StageMap> stages, final List<String> errors) {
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
    }

    /** What the HEAD stage's inputs carry: param → the column each supplies it in. */
    private static Map<String, String> seedCarrier(final String id, final JsonNode pipeline,
            final List<VirtualScopes.StageMap> stages,
            final Function<String, List<ScopeParam>> paramsOf,
            final List<String> errors) {
        final Map<String, String> carrier = new LinkedHashMap<>();
        for (final String head : headInputs(pipeline.path(0))) {
            mappedFor(head, stages).forEach((paramId, supplied) -> {
                final String column = columnOf(paramsOf.apply(head), paramId);
                if (supplied.ref() == null || column == null) {
                    return;   // a pinned side carries a constant, not a scope the other side differs on
                }
                final String existing = carrier.putIfAbsent(supplied.ref(), column);
                if (existing != null && !existing.equals(column)) {
                    // Only a union reaches here, and its members are schema-aligned: two of them
                    // carrying one param in different columns leaves the merged rows with no single
                    // column a predicate could narrow on.
                    errors.add(id + ": union inputs carry param '" + supplied.ref()
                            + "' in different columns ('" + existing + "' and '" + column
                            + "'), so the merged rows have no one column to scope by");
                }
            });
        }
        return carrier;
    }

    /**
     * One stage, and what it does to the scope the pipeline is carrying.
     *
     * <p>Each operator that can break the link between a param and its column breaks it differently.
     * A JOIN can equate it to a new column, which is a translation to follow; its `select` writes
     * columns too, but one colliding with a live carrier is already refused by the pipeline factory,
     * so a select can only introduce a NEW name — never rebind a carried one. An AGGREGATE that
     * does not group by it COLLAPSES two scopes into one row — the
     * failure §5 names first, and the one that has to be refused at the aggregate rather than
     * inferred from the output schema, because a later stage can put the NAME back. A DERIVE that
     * writes a carrier column rebinds the scope to an arbitrary expression. A PROJECT that narrows
     * one out leaves every demanded scope's rows flowing on with nothing to tell them apart.
     *
     * <p>All three are refused HERE rather than inferred from the output schema, and a project is
     * not the exception it first looks like. Merely forgetting the claim would also forget every
     * rule that reads it — the aggregate rule and the join rule go quiet for the rest of the
     * pipeline — so a single project turned a four-error refusal into an accepted document whose
     * later join re-seeded the carrier from a second scoped input. A scope's column survives every
     * stage, which is what §5 says.
     */
    private static void carryThrough(final String id, final JsonNode stage, final int index,
            final List<VirtualScopes.StageMap> stages, final Map<String, String> carrier,
            final Function<String, List<ScopeParam>> paramsOf,
            final List<String> errors) {
        switch (stage.path("op").asText("")) {
            case "join" -> checkJoin(id, stage, stages, carrier, paramsOf, errors);
            case "project" -> {
                // REFUSED, not dropped. Dropping the claim also drops every rule that reads it: the
                // aggregate rule below and the join rule both go quiet for the rest of the
                // pipeline, so one `project` turned a document refused with four errors — including
                // "aggregates away", the failure §5 names first — into an accepted one, whose later
                // join re-seeded the carrier from a second scoped input and made rule 4c agree.
                // There is no legitimate document behind it either: if nothing re-carries the
                // param, 4c refuses anyway; if something does, that is precisely the unsafe case.
                final Set<String> kept = new LinkedHashSet<>();
                stage.path("columns").forEach(column -> kept.add(column.asText("")));
                carrier.forEach((param, column) -> {
                    if (!kept.contains(column)) {
                        errors.add(id + ": stage " + index + " projects away '" + column
                                + "', which carries param '" + param + "' — every demanded scope's"
                                + " rows would continue with nothing to tell them apart, and a"
                                + " later stage could re-create the name from another column");
                    }
                });
            }
            case "aggregate" -> {
                final Set<String> groupBy = new LinkedHashSet<>();
                stage.path("groupBy").forEach(column -> groupBy.add(column.asText("")));
                carrier.forEach((param, column) -> {
                    if (!groupBy.contains(column)) {
                        errors.add(id + ": stage " + index + " aggregates away '" + column
                                + "', which carries param '" + param + "' — two scopes' rows would"
                                + " collapse into one group, so a scoped aggregate must group by it");
                    }
                });
            }
            case "derive" -> stage.path("columns").forEach(column -> {
                final String declared = column.path("id").asText("");
                carrier.forEach((param, carried) -> {
                    if (carried.equals(declared)) {
                        errors.add(id + ": stage " + index + " derives '" + declared
                                + "', which carries param '" + param + "' — a derived column is an"
                                + " expression, not the scope the source was asked for");
                    }
                });
            });
            default -> { /* filter and union change no binding */ }
        }
    }

    /**
     * Whether a subscription always carries a value for this own param.
     *
     * <p>A runtime-presence question, not a provenance one — which is the distinction the design gate
     * for #187 caught. A {@code literal} is injected by {@code ScopeResolver} only if its declaration
     * carries a {@code value}, and the member is fenced at metadataVersion 1.21, so a literal from an
     * older document has nothing to inject. Keying this on the provenance alone would answer "always
     * present" for precisely the documents where nothing fills it.
     */
    private static boolean alwaysPresent(final ScopeParam param) {
        if (ScopeParam.PROVENANCE_LITERAL.equals(param.provenance())) {
            return param.literalValue() != null;   // injected iff the declaration carries one (#187)
        }
        return param.required() || ScopeParam.PROVENANCE_PRINCIPAL.equals(param.provenance());
    }

    /** A compiled column type under the name a document declares it by (ScopeParam.type). */
    private static String declaredAs(final FieldType type) {
        // No null branch: the only caller has already established the column is in the schema. And
        // ENUM is not "string" here even though both carry a String — publish refuses `string` on
        // an enum column for a source table, and a second opinion about that is two-gate drift.
        return switch (type) {
            case STRING -> "string";
            case ENUM -> "enum";
            case INT64 -> "int64";
            case FLOAT64 -> "float64";
            case DECIMAL -> "decimal";
            case BOOL -> "bool";
            case TIMESTAMP -> "timestamp";
            default -> "bytes";
        };
    }

    /** The tables one stage reads — the ONE derivation, shared with publish (see ParamMap). */
    private static Set<String> stageInputs(final JsonNode stage, final int index) {
        return ParamMap.inputsOf(stage, index);
    }

    /**
     * What the head stage contributes to the LEFT of a later join: its `input`, or a union's
     * `inputs[]` — never a join's `right`.
     *
     * <p>Deliberately not {@link #stageInputs}, which includes the right because rule 2 must check
     * it. A head stage may itself be a join, and folding its right into the left side made the rule
     * compare a table with itself and demand {@code on} equate a column to itself — a refusal with
     * no defect behind it, which is as bad as a check that never fires.
     */
    private static Set<String> headInputs(final JsonNode head) {
        final Set<String> inputs = new LinkedHashSet<>(ParamMap.inputsOf(head, 0));
        if (!"union".equals(head.path("op").asText(""))) {
            inputs.retainAll(Set.of(head.path("input").asText("")));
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
     * One join, checked against what the PIPELINE currently carries — and then updating it.
     *
     * <p>For every param the right side is scoped by, if the left already carries that param the
     * {@code on} map must equate the two columns; otherwise one scope's left rows enrich from
     * another scope's right rows, which is no error at all, just wrong data for a user who asked for
     * neither. A param the left does NOT carry is unconstrained — there is nothing to cross — but it
     * becomes the pipeline's once the join exposes its column, so a LATER join is constrained by it.
     *
     * <p>An equated pair collapses to the left's column, so a param the left already carried keeps
     * the column it had: that is the translation this whole rule exists to follow.
     *
     * <p>A SELF-JOIN is not exempt, though "the same table at the same scope on both sides" sounds
     * like it should be. The two sides are independent taps of ONE store, and that store holds every
     * scope anyone demanded — the per-subscription predicate narrows at the very end, on the LEFT's
     * columns. So a self-join on `name` alone attaches an arbitrary other directory's row and the
     * predicate then passes it, which is this rule's own failure wearing a disguise.
     */
    private static void checkJoin(final String id, final JsonNode stage,
            final List<VirtualScopes.StageMap> allStages, final Map<String, String> carrier,
            final Function<String, List<ScopeParam>> paramsOf,
            final List<String> errors) {
        final String right = stage.path("right").asText("");
        if (right.isEmpty()) {
            return;   // unreachable: parsePipeline already throws on a join with no `right`
        }
        // `on` is an OBJECT of leftColumn -> rightColumn (the parser reads it that way), and it is
        // already multi-column — which is why this rule needs no change to the operator.
        final Set<String> equated = new LinkedHashSet<>();
        stage.path("on").properties().forEach(on ->
                equated.add(on.getKey() + "=" + on.getValue().asText("")));
        final Map<String, String> joined = new LinkedHashMap<>();
        mappedFor(right, allStages).forEach((paramId, supplied) -> {
            if (supplied.ref() == null) {
                return;   // a pinned side carries a constant, not a scope the other side differs on
            }
            final String rightColumn = columnOf(paramsOf.apply(right), paramId);
            if (rightColumn == null) {
                return;
            }
            final String leftColumn = carrier.get(supplied.ref());
            if (leftColumn == null) {
                // The left does not carry this param, so nothing crosses HERE — but the join is how
                // it starts carrying one, and a later join must then be constrained by it. Two ways
                // in, and `on` is the stronger: an equated left column is constrained to equal the
                // right's, so it carries the param under its own name. Otherwise the param reaches
                // the output only if `select` exposes its column, under that output name.
                equatedWith(stage, rightColumn)
                        .or(() -> selectedAs(stage, rightColumn))
                        .ifPresent(column -> joined.put(supplied.ref(), column));
                return;
            }
            if (!equated.contains(leftColumn + "=" + rightColumn)) {
                errors.add(id + ": join on '" + right + "' must equate '" + leftColumn + "' with '"
                        + rightColumn + "' — both carry param '" + supplied.ref()
                        + "', and without it one scope's rows would enrich from another's");
            }
        });
        carrier.putAll(joined);
    }

    /** The LEFT column a join's `on` equates one of the right's columns to, if it equates one. */
    private static Optional<String> equatedWith(final JsonNode stage, final String rightColumn) {
        return stage.path("on").properties().stream()
                .filter(entry -> rightColumn.equals(entry.getValue().asText("")))
                .map(Map.Entry::getKey).findFirst();
    }

    /** The output name a join's `select` exposes one of the right's columns under, if it does. */
    private static Optional<String> selectedAs(final JsonNode stage, final String rightColumn) {
        return stage.path("select").properties().stream()
                .filter(entry -> rightColumn.equals(entry.getValue().asText("")))
                .map(Map.Entry::getKey).findFirst();
    }

    /**
     * One input's mapping.
     *
     * <p>Merged across stages, which is now a formality: a map may only be keyed by an input its own
     * stage reads (ParamMap, both gates), so an input read once has exactly one map, and an input
     * read twice with two maps is refused outright by {@link #checkNoDoubleUse}. Before that rule
     * reached reconcile, this merge was the mechanism by which a stray map keyed by a table another
     * stage read could silently override the real one.
     */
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
        final Object coerced = coerceLiteral(param, literalOf(supplied));
        if (coerced == null) {
            errors.add(id + ": input '" + input + "' param '" + param.id() + "' is " + param.type()
                    + ", which its literal " + supplied.literal() + " is not"
                    + ("decimal".equals(param.type())
                            ? " — a decimal literal takes the STRING form, e.g. \"1.50\", because"
                                    + " JSON parses a number as a double and the scale is lost"
                            : ""));
        } else if (!param.permitsValue(coerced)) {
            // `values`/`pattern` are what an app constrains up front SO THE SOURCE NEVER SEES THE
            // REST, and the resolver enforces them on every client-supplied value. A paramMap
            // literal is a second path to the same param, and it is a compile-time constant — so
            // skipping the check here would hand the source a scope its own declaration forbids.
            errors.add(id + ": input '" + input + "' param '" + param.id() + "' does not permit "
                    + supplied.literal() + " — its own declaration constrains the values it takes");
        }
    }

    /**
     * A `ref` must be at least as REQUIRED as the param it supplies.
     *
     * <p>An own param that a subscription can omit is an unscoped demand waiting to happen: the
     * substituted scope is simply absent and the input is demanded with an EMPTY scope — the
     * "all files" fabrication §3 exists to refuse, produced by a document that looked like it
     * scoped something.
     *
     * <p>"Can omit" is not `!required`. A `principal` param is injected from the session whether or
     * not it is required ({@code ScopeResolver}), so an optional one is always there — refusing it
     * would deny on the own side the very fact rule 2 asserts on the input side, twelve lines up. A
     * `literal`-provenance param is the same once it carries a value (#187): the resolver injects it
     * whether or not it is required, so it too is always there. One that carries NO value — a literal
     * declared below metadataVersion 1.21, which is the only way to have one — is the mirror image,
     * and a REQUIRED one of those is still never there.
     */
    private static void checkRequired(final String id, final String input, final ScopeParam param,
            final Supplied supplied, final List<ScopeParam> ownParams, final List<String> errors) {
        if (supplied.ref() == null) {
            return;   // NOT gated on the INPUT param's `required`: rule 2 stopped trusting that
        }
        ownParams.stream().filter(own -> own.id().equals(supplied.ref())).findFirst()
                .filter(own -> !alwaysPresent(own))
                .ifPresent(own -> errors.add(id + ": input '" + input + "' param '"
                        + param.id() + "' is supplied by '" + own.id() + "', which is "
                        + ("literal".equals(own.provenance())
                                // Reached only for a literal with NO value — one declared below the
                                // 1.21 fence. A literal that carries one is `alwaysPresent` and never
                                // arrives here (#187).
                                ? "fixed by its own declaration, which carries no value at this"
                                        + " document's metadataVersion"
                                : "optional")
                        + " — a subscription without it would demand '" + input
                        + "' with no scope at all"));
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
     * <p>A {@code decimal} takes ONLY the string form, for the same reason: JSON's {@code 1.50} is
     * parsed as a double and its trailing zero is gone before anything here sees it, so a numeric
     * decimal literal would pin a scope that matches no row and says nothing about it (#186).
     */
    static @Nullable Object coerceLiteral(final ScopeParam param, final JsonNode literal) {
        // Delegates: the JSON-kind rule and the coercion are ONE rule, and they live where publish can
        // apply them too. Keeping a copy here is the two-gate drift #138 was filed for — and it had
        // already started: a per-type kind list written independently said `float64` takes "a JSON
        // number", while this one required finiteness, so `1e400` would have been admitted as an
        // Infinity scope by one gate and refused by the other.
        //
        // The strictness the two rationales argue for travels with the rule. A `decimal` literal takes
        // the STRING form and only the string form, because JSON parses 1.50 as a double and the scale
        // is gone before anything here sees it — the one kind whose looser reading is silently wrong
        // rather than merely absent (#186). `ScopeParam#coerce` is deliberately lenient in the other
        // direction, for the wire, where a client sends a pid as the text "4821".
        return ParamValues.fromLiteral(param.type(), literal);
    }

    /**
     * The literal of a {@code paramMap} value that has no {@code ref}: {@link ParamMap#parse} builds
     * each value with exactly one of the two set.
     */
    static JsonNode literalOf(final Supplied supplied) {
        return Objects.requireNonNull(supplied.literal(),
                "ParamMap.parse builds a value with exactly one of ref and literal");
    }

    private static @Nullable String columnOf(final List<ScopeParam> params, final String paramId) {
        return params.stream().filter(p -> p.id().equals(paramId))
                .map(ScopeParam::column).findFirst().orElse(null);
    }

    private static void checkNoDoubleUse(final String id, final JsonNode pipeline,
            final List<VirtualScopes.StageMap> stages, final List<String> errors) {
        // Refused when TWO stages each carry a map for one input, which is the genuinely ambiguous
        // case: `mappedFor` merges them by input name, so the second silently wins. ONE map is not
        // ambiguous wherever it sits — both occurrences then read that table at one scope, which
        // §5 says is unaffected. Keying this on "the second occurrence has a map" made the same
        // document legal or illegal depending on which stage the author wrote the map, and refused
        // it with a reason ("cannot say which use it means") that was not what happened.
        final Map<String, Integer> mapped = new LinkedHashMap<>();
        final Set<String> scopedTwice = new LinkedHashSet<>();
        for (int i = 0; i < stages.size(); i++) {
            for (final String input : stageInputs(pipeline.path(i), i)) {
                // The count alone is the test: merge() runs at most once per (stage, input), so a
                // value above 1 means a SECOND stage carried a map for this input.
                if (!stages.get(i).forInput(input).isEmpty()
                        && mapped.merge(input, 1, Integer::sum) > 1) {
                    scopedTwice.add(input);
                }
            }
        }
        scopedTwice.forEach(table -> errors.add(id + ": reads '" + table
                + "' more than once with a paramMap — a map keyed by input name cannot say which use"
                + " it means, so two scopes of one table in one pipeline are refused"));
    }
}
