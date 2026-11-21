/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.view.vtable.AggregateFn;
import com.soliscode.webui.view.vtable.AggregateSpec;
import com.soliscode.webui.view.vtable.AggregateType;
import com.soliscode.webui.view.vtable.JoinOn;
import com.soliscode.webui.view.vtable.OperatorSink;
import com.soliscode.webui.view.vtable.StageSpec;
import com.soliscode.webui.view.vtable.VirtualTablePipelineFactory;
import com.soliscode.webui.view.vtable.VirtualTableSpec;

/**
 * Parses an Application Definition's doc-07 {@code tables[]} into a {@link VirtualTableCatalog} (issue #45):
 * the layer that meets both {@code webui-metadata} (JSON) and {@code webui-view-engine} (the typed pipeline
 * model), mirroring {@link MetadataSourceReconciler}. It bridges the JSON pipeline shape to the typed
 * {@link VirtualTableSpec}, resolving these JSON↔typed gaps:
 *
 * <ul>
 *   <li>the source table is the first stage's {@code input} (only the head owns {@code input}; a later
 *       stage declaring it is rejected — the model is a single streaming head);</li>
 *   <li>a {@code join}'s {@code on} map {@code {left: right}} becomes a {@code List<JoinOn>};</li>
 *   <li>an {@code aggregate}'s output carrier is inferred from the {@code of} column's type (the JSON has
 *       none): {@code COUNT}→int64; {@code SUM} preserves the input carrier (int64/float64/decimal); {@code
 *       AVG} widens to a fractional carrier (int64/float64→float64, decimal→decimal) so an integer average
 *       is not truncated.</li>
 * </ul>
 *
 * <p>Virtual tables may read other virtual tables (a DAG), so they are resolved in dependency order — a
 * dependent is compiled only once every input (a source, or an already-resolved virtual table) is known,
 * so its input schemas are the inputs' true output schemas. An unresolvable set (a cycle, or an unknown
 * input) is rejected. Each virtual table is finally compiled through {@link VirtualTablePipelineFactory} —
 * the authoritative type-check — so a definition the factory rejects never reaches the catalog.
 */
public final class VirtualTableSpecParser {

    private static final OperatorSink NO_OUTPUT = delta -> { };

    private VirtualTableSpecParser() {
    }

    /**
     * What every {@code type: source} table declares about how its rows arrive (ADR-0035 §4).
     *
     * <p>Reachable WITHOUT compiling any pipeline, deliberately. It describes PHYSICAL tables, whose
     * reconciliation into the plugin host does not depend on whether some virtual table compiled —
     * so a catalog that refuses must not take the classification down with it, or a subscription to
     * an ordinary pull table stops being told its rows are a prefix because an unrelated pipeline is
     * broken. That is the same walk {@link #parse} does, made reachable on its own rather than
     * duplicated: reading a declared mode cannot fail, and there is nothing here to keep in step.
     *
     * @param root the Application Definition's JSON
     * @return each {@code type: source} table's id → what it declares about its feed, in document order
     */
    public static Map<String, DeclaredFeed> sourceFeeds(final JsonNode root) {
        final Map<String, DeclaredFeed> feeds = new LinkedHashMap<>();
        for (final JsonNode table : root.path("tables")) {
            final String id = table.path("id").asText("");
            if (!id.isEmpty() && "source".equals(table.path("type").asText(""))) {
                feeds.put(id, DeclaredFeed.of(table));
            }
        }
        return feeds;
    }

    /**
     * Is {@code id} ON a cycle, as opposed to merely downstream of one?
     *
     * <p>Walks only the still-pending tables, because a resolved or source input cannot be part of
     * what blocked this one. Asking "can I reach myself" is what separates a cycle's members from
     * their dependents, and the distinction matters because the message sends someone to edit a
     * document: a table downstream of `a -> b -> a` has nothing wrong with it.
     */
    private static boolean onCycle(final String id, final Map<String, JsonNode> nodes,
            final Set<String> pending) {
        return reaches(id, id, nodes, pending, new LinkedHashSet<>());
    }

    /** The pending tables reachable from {@code id} that are themselves on a cycle. */
    private static List<String> cycleThrough(final String id, final Map<String, JsonNode> nodes,
            final Set<String> pending) {
        return pending.stream()
                .filter(other -> onCycle(other, nodes, pending)
                        && reaches(id, other, nodes, pending, new LinkedHashSet<>()))
                .sorted().toList();
    }

    /**
     * A virtual table's declaration by id. Every id asked about is in {@code pending}, which starts as
     * a copy of the virtual tables' ids and only shrinks, and {@code nodes} is always those tables.
     */
    private static JsonNode nodeOf(final Map<String, JsonNode> nodes, final String id) {
        return Objects.requireNonNull(nodes.get(id), "a pending id is a virtual table's id");
    }

    private static boolean reaches(final String from, final String target,
            final Map<String, JsonNode> nodes, final Set<String> pending,
            final Set<String> seen) {
        for (final String input : inputTables(nodeOf(nodes, from))) {
            if (!pending.contains(input)) {
                continue;   // resolved or a source: it is not what blocked anything
            }
            if (input.equals(target) || (seen.add(input)
                    && reaches(input, target, nodes, pending, seen))) {
                return true;
            }
        }
        return false;
    }

    /** A refusal names its table, whether or not the check that produced it remembered to. */
    private static String prefixed(final String id, final RuntimeException e) {
        final String message = e.getMessage();
        if (message == null) {
            return id + ": " + e;
        }
        return message.startsWith(id + ":") ? message : id + ": " + message;
    }

    /**
     * Compile every {@code type: virtual} table under {@code root.tables[]} into a resolved catalog.
     *
     * @param root the Application Definition's JSON
     * @return the catalog: the source schemas and feeds, every virtual table that compiled (in dependency
     *         order), and a refusal for each that did not
     */
    public static VirtualTableCatalog parse(final JsonNode root) {
        final Map<String, Map<String, FieldType>> sourceSchemas = new LinkedHashMap<>();
        final Map<String, List<String>> sourceKeys = new LinkedHashMap<>();
        final Map<String, List<ScopeParam>> sourceParams = new LinkedHashMap<>();

        final Map<String, JsonNode> virtualNodes = new LinkedHashMap<>();
        readTables(root, sourceSchemas, sourceKeys, sourceParams, virtualNodes);

        final Map<String, VirtualTableCatalog.Compiled> resolved = new LinkedHashMap<>();
        final Map<String, String> refused = new LinkedHashMap<>();
        // ONE memo for the whole document: a table's entry count is the same wherever it is read
        // from, so a diamond counts each member once (#236).
        final Map<String, Long> reachCounts = new LinkedHashMap<>();
        final Set<String> pending = new LinkedHashSet<>(virtualNodes.keySet());
        boolean progressed = true;
        while (!pending.isEmpty() && progressed) {
            progressed = false;
            for (final Iterator<String> it = pending.iterator(); it.hasNext();) {
                final String id = it.next();
                final Set<String> inputs = inputTables(nodeOf(virtualNodes, id));
                if (inputs.stream().anyMatch(refused::containsKey)) {
                    // A dependent of a refused table can never become resolvable, so it is refused
                    // now rather than left to the leftover pass — which would report it as a cycle.
                    refused.put(id, id + ": depends on refused input(s) "
                            + inputs.stream().filter(refused::containsKey).sorted().toList());
                    it.remove();
                    progressed = true;
                    continue;
                }
                final boolean ready = inputs.stream()
                        .allMatch(t -> sourceSchemas.containsKey(t) || resolved.containsKey(t));
                if (!ready) {
                    continue; // an input is not resolved yet — try again on the next pass
                }
                // ISOLATED per table (#188). One bad table used to abort the whole catalog, so the
                // publish gate could only ever name the first one the loop happened to reach — an
                // author fixing a document learned about one break at a time. A refused table is
                // simply absent from `resolved`, which is the state the serve side already skips.
                try {
                    final VirtualTableCatalog.Compiled compiled = compile(id, nodeOf(virtualNodes, id),
                            sourceSchemas, sourceKeys, sourceParams, resolved);
                    resolved.put(id, compiled);
                    // COUNTED, not materialised (#236). A chain of diamonds multiplies the entries
                    // `VirtualScopeContract.reach` records — doubling per level, 49,149 at 43 tables
                    // — and the walk's #234 memo cannot shrink an output that is itself exponential.
                    // Checked here because every input is already in `resolved` (the `ready` test
                    // above), so the recurrence reads its inputs' counts and never walks twice.
                    //
                    // AFTER the put, so the count can read this table's own mapping, and removed
                    // again on refusal: a table over the cap must not be in `resolved`, or the serve
                    // side would materialise exactly what was just refused.
                    final long entries = VirtualScopeReach.reachedEntries(id, resolved, reachCounts);
                    if (entries >= VirtualScopeReach.MAX_REACHED_ENTRIES) {
                        resolved.remove(id);
                        reachCounts.remove(id);
                        refused.put(id, id + ": reaches at least " + entries + " scope entries, over"
                                + " the limit of " + VirtualScopeReach.MAX_REACHED_ENTRIES
                                + " — the pipeline's routes MULTIPLY, so this is about how the inputs"
                                + " fan in rather than how many tables there are. Entries are an"
                                + " upper bound on distinct scopes; each one is demanded separately"
                                + " on every subscribe");
                    }
                } catch (final RuntimeException e) {
                    // PREFIXED with the table id unless the thrower already did it. Most of the
                    // checks in this file throw `id + ": ..."`, but not all — the CEL/type errors
                    // come back as bare sentences ("filter expression must be boolean, but ..."), and
                    // a bare sentence was fine while one failure aborted the catalog. Now that every
                    // refusal is reported together, a message that does not say WHICH table it is
                    // about makes the list unusable. Found by writing the test for the list.
                    refused.put(id, prefixed(id, e));
                }
                it.remove();
                progressed = true;
            }
        }
        refuseUnresolved(pending, virtualNodes, sourceSchemas, refused);
        return new VirtualTableCatalog(sourceSchemas, sourceFeeds(root), resolved, refused);
    }

    /** Index {@code root.tables[]}: each source table's schema, key and params, and each virtual table's node. */
    private static void readTables(final JsonNode root, final Map<String, Map<String, FieldType>> sourceSchemas,
            final Map<String, List<String>> sourceKeys, final Map<String, List<ScopeParam>> sourceParams,
            final Map<String, JsonNode> virtualNodes) {
        for (final JsonNode table : root.path("tables")) {
            final String id = table.path("id").asText("");
            if (id.isEmpty()) {
                continue;
            }
            switch (table.path("type").asText("")) {
                case "source" -> {
                    sourceSchemas.put(id, columns(table.path("columns")));
                    sourceKeys.put(id, strings(table.path("key")));
                    sourceParams.put(id, table.path("params").valueStream().map(ScopeParam::of).toList());
                }
                case "virtual" -> virtualNodes.put(id, table);
                default -> { /* other table kinds are not this parser's concern */ }
            }
        }
    }

    /** Refuse every table still {@code pending} once nothing more resolves, each with its own blame. */
    private static void refuseUnresolved(final Set<String> pending, final Map<String, JsonNode> virtualNodes,
            final Map<String, Map<String, FieldType>> sourceSchemas, final Map<String, String> refused) {
        // Whatever is still pending cannot be resolved, and the reasons want DIFFERENT blame. Three
        // of them, because "everything left is a cycle" sends an author to edit a table that is fine:
        // a graph `a -> b -> a` with `top -> a` leaves all three pending and only two are cyclic.
        for (final String id : pending) {
            final Set<String> inputs = inputTables(nodeOf(virtualNodes, id));
            final List<String> unknown = inputs.stream()
                    .filter(t -> !sourceSchemas.containsKey(t) && !virtualNodes.containsKey(t))
                    .sorted().toList();
            if (!unknown.isEmpty()) {
                // An unknown input belongs to the table that NAMES it, which is the document the
                // author has to edit.
                refused.put(id, id + ": unknown input table(s) " + unknown);
            } else if (onCycle(id, virtualNodes, pending)) {
                // A cycle has no single owner, so every member gets the same message — blaming one
                // would send the author to an arbitrary table.
                refused.put(id, id + ": cannot be resolved (a cycle through "
                        + cycleThrough(id, virtualNodes, pending) + ")");
            } else {
                // Downstream of something unresolvable, which is not the same as being part of it.
                refused.put(id, id + ": depends on unresolvable input(s) "
                        + inputs.stream().filter(pending::contains).sorted().toList());
            }
        }
    }

    private static VirtualTableCatalog.Compiled compile(final String id, final JsonNode node,
            final Map<String, Map<String, FieldType>> sourceSchemas,
            final Map<String, List<String>> sourceKeys,
            final Map<String, List<ScopeParam>> sourceParams,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        final JsonNode pipeline = node.path("pipeline");
        final JsonNode head = pipeline.path(0);
        // A union head declares an ordered `inputs` list (precedence) instead of a single `input`; the
        // source table is the first (highest-precedence) input.
        final boolean union = "union".equals(head.path("op").asText(""));
        final List<String> unionInputs = union ? strings(head.path("inputs")) : List.of();
        final String sourceTable = headInput(id, head, union, unionInputs);
        final Function<String, @Nullable Map<String, FieldType>> schemaOf = schemaOf(sourceSchemas, resolved);
        final Map<String, FieldType> sourceSchema = schemaOf.apply(sourceTable);
        if (sourceSchema == null) {
            throw new IllegalArgumentException(id + ": unknown source table '" + sourceTable + "'");
        }

        final List<String> sourceKey = keyOf(sourceTable, sourceKeys, resolved);
        final List<StageSpec> stages = parsePipeline(id, pipeline, sourceSchema, sourceKey, schemaOf);
        final VirtualTableSpec spec = new VirtualTableSpec(id, sourceTable, stages);

        final Set<String> inputs = inputTables(node);
        final Map<String, Map<String, FieldType>> inputSchemas = inputSchemas(id, inputs, schemaOf);
        // Union inputs must share the head input's KEY (the factory checks column/type alignment; only the
        // parser has the per-table keys). A same-schema-but-different-key merge would misrepresent identity.
        if (union) {
            requireUnionKeys(id, unionInputs, sourceTable, sourceKey, sourceKeys, resolved);
        }
        // The factory is the authoritative type-check: a bad expression / mistyped join / non-numeric
        // aggregate throws here, so a broken pipeline never enters the catalog. It also reports the output.
        final Map<String, FieldType> outputSchema =
                VirtualTablePipelineFactory.compile(spec, inputSchemas, NO_OUTPUT).outputSchema();

        final List<String> key = strings(node.path("key"));
        requireKey(id, key, actualKey(sourceTable, pipeline, sourceKeys, resolved), outputSchema);
        // Scope handling (ADR-0035 §5): a virtual table may declare params of its own, and each stage
        // maps them onto its inputs'. The SHAPE of a map is the document's and is checked at publish,
        // in the same ParamMap this calls; what it MEANS needs the compiled pipeline — which columns a
        // stage emits, what key it produces, what an input's params are — and is checked here. A
        // pipeline that fails any of it is refused entirely, as a structurally broken one already is.
        final List<ScopeParam> params = node.path("params").valueStream().map(ScopeParam::of).toList();
        final List<VirtualScopes.StageMap> stageMaps = new ArrayList<>();
        final List<String> mapErrors = new ArrayList<>();
        for (int i = 0; i < pipeline.size(); i++) {
            stageMaps.add(VirtualScopes.parse(pipeline.get(i), i, id + "/pipeline/" + i, mapErrors));
        }
        final Function<String, List<ScopeParam>> paramsOf = paramsOf(sourceParams, resolved);
        if (!mapErrors.isEmpty()) {
            // Stop at the SYNTAX. A value that did not parse was dropped, so every rule below would
            // then report a param nothing supplies — one typo as a page of unrelated errors.
            throw new IllegalArgumentException(String.join("; ", mapErrors));
        }
        final List<String> errors = VirtualScopeChecks.check(id, node, params, stageMaps, paramsOf,
                key, outputSchema);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
        return new VirtualTableCatalog.Compiled(spec, outputSchema, key, inputs,
                physicalClosure(inputs, sourceSchemas, resolved), params,
                new VirtualScopes.ScopedVirtualTable(VirtualScopes.compile(stageMaps, paramsOf)),
                scopedInputs(inputs, sourceParams, resolved));
    }

    /** The head stage's source table: a union's first input, else its {@code input}; refused when absent. */
    private static String headInput(final String id, final JsonNode head, final boolean union,
            final List<String> unionInputs) {
        if (union) {
            if (unionInputs.size() < 2) {
                throw new IllegalArgumentException(id + ": a union must merge at least two inputs");
            }
            requireNoDuplicates(id, "union inputs", unionInputs);
        }
        final String sourceTable = union ? unionInputs.get(0) : head.path("input").asText("");
        if (sourceTable.isEmpty()) {
            throw new IllegalArgumentException(id + ": the first pipeline stage must declare an 'input'");
        }
        return sourceTable;
    }

    /** A table's output schema: a source's declared columns, or a resolved virtual input's output; else null. */
    private static Function<String, @Nullable Map<String, FieldType>> schemaOf(
            final Map<String, Map<String, FieldType>> sourceSchemas,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        return table -> {
            if (sourceSchemas.containsKey(table)) {
                return sourceSchemas.get(table);
            }
            final VirtualTableCatalog.Compiled input = resolved.get(table);
            return input == null ? null : input.outputSchema();
        };
    }

    /** A table's declared params: a source's, or a resolved virtual input's; else none. */
    private static Function<String, List<ScopeParam>> paramsOf(
            final Map<String, List<ScopeParam>> sourceParams,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        return table -> {
            if (sourceParams.containsKey(table)) {
                return sourceParams.get(table);
            }
            final VirtualTableCatalog.Compiled input = resolved.get(table);
            return input == null ? List.of() : input.params();
        };
    }

    /** Each input's schema, in input order; refused when an input has none. */
    private static Map<String, Map<String, FieldType>> inputSchemas(final String id, final Set<String> inputs,
            final Function<String, @Nullable Map<String, FieldType>> schemaOf) {
        final Map<String, Map<String, FieldType>> inputSchemas = new LinkedHashMap<>();
        for (final String input : inputs) {
            final Map<String, FieldType> schema = schemaOf.apply(input);
            if (schema == null) {
                throw new IllegalArgumentException(id + ": unknown input table '" + input + "'");
            }
            inputSchemas.put(input, schema);
        }
        return inputSchemas;
    }

    /** Every union input is keyed as the head input is. */
    private static void requireUnionKeys(final String id, final List<String> unionInputs,
            final String sourceTable, final List<String> sourceKey, final Map<String, List<String>> sourceKeys,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        for (final String input : unionInputs) {
            if (!keyOf(input, sourceKeys, resolved).equals(sourceKey)) {
                throw new IllegalArgumentException(id + ": union input '" + input
                        + "' key " + keyOf(input, sourceKeys, resolved)
                        + " does not match the head input '" + sourceTable + "' key " + sourceKey);
            }
        }
    }

    /**
     * The declared key must match the pipeline's ACTUAL output keying, not merely be a subset of the
     * columns: an aggregate re-keys its output by the group-by; every other stage preserves the input
     * RecordKey (so the key stays the source's, which must survive to the output). A mismatch would
     * misrepresent row identity to clients.
     */
    private static void requireKey(final String id, final List<String> key, final List<String> actualKey,
            final Map<String, FieldType> outputSchema) {
        if (key.isEmpty()) {
            throw new IllegalArgumentException(id + ": a virtual table must declare a non-empty key");
        }
        requireNoDuplicates(id, "key", key);
        // Exact ORDER, not just set: the RecordKey (Keys.composite) is built from the key values in order,
        // so [symbol, account] is a different identity than [account, symbol].
        if (!key.equals(actualKey)) {
            throw new IllegalArgumentException(id + ": declared key " + key
                    + " does not match the pipeline's output key " + actualKey);
        }
        for (final String keyColumn : key) {
            if (!outputSchema.containsKey(keyColumn)) {
                // e.g. a project narrowed a source key column out of the output (so it is unkeyable).
                throw new IllegalArgumentException(
                        id + ": key column '" + keyColumn + "' is not in the output schema");
            }
        }
    }

    /**
     * Parse the pipeline stages, threading the {@code column → type} schema through each stage exactly as
     * {@link VirtualTablePipelineFactory} does — needed to infer an aggregate's carrier from its {@code of}
     * column's type at the point the aggregate runs (after any upstream project/join/derive).
     */
    private static List<StageSpec> parsePipeline(final String id, final JsonNode pipeline,
            final Map<String, FieldType> sourceSchema, final List<String> sourceKey,
            final Function<String, @Nullable Map<String, FieldType>> schemaOf) {
        final Map<String, FieldType> schema = new LinkedHashMap<>(sourceSchema);
        List<String> currentKey = sourceKey; // re-keyed by an aggregate; other stages preserve it
        final List<StageSpec> stages = new ArrayList<>();
        for (int i = 0; i < pipeline.size(); i++) {
            final JsonNode stage = pipeline.get(i);
            if (i > 0 && !stage.path("input").asText("").isEmpty()) {
                throw new IllegalArgumentException(
                        id + ": only the first pipeline stage may declare 'input'");
            }
            switch (stage.path("op").asText("")) {
                case "filter" -> stages.add(new StageSpec.Filter(reqText(stage, "expr", id)));
                case "project" -> stages.add(project(id, stage, schema));
                case "derive" -> stages.add(derive(id, stage, schema, currentKey));
                case "join" -> stages.add(join(id, stage, schema, currentKey, schemaOf));
                case "aggregate" -> {
                    final StageSpec.Aggregate aggregate = aggregateStage(id, stage, schema);
                    stages.add(aggregate);
                    currentKey = aggregate.groupBy(); // the aggregate re-keys its output by the group-by
                }
                case "union" -> {
                    if (i != 0) {
                        throw new IllegalArgumentException(id + ": union must be the head (first) pipeline stage");
                    }
                    // The merged output has the head input's schema + key (both preserved here); the factory
                    // validates the other inputs are schema-aligned, and compile() validates their keys.
                    stages.add(new StageSpec.Union(strings(stage.path("inputs"))));
                }
                default -> throw new IllegalArgumentException(
                        id + ": unsupported pipeline op '" + stage.path("op").asText("") + "'");
            }
        }
        return stages;
    }

    /** A {@code project} stage, narrowing {@code schema} to its columns. */
    private static StageSpec.Project project(final String id, final JsonNode stage,
            final Map<String, FieldType> schema) {
        final List<String> cols = strings(stage.path("columns"));
        final StageSpec.Project project = new StageSpec.Project(cols);
        final Map<String, FieldType> narrowed = new LinkedHashMap<>();
        for (final String col : cols) {
            narrowed.put(col, require(schema, col, id));
        }
        schema.clear();
        schema.putAll(narrowed);
        return project;
    }

    /** A {@code derive} stage, adding its columns to {@code schema}. */
    private static StageSpec.Derive derive(final String id, final JsonNode stage,
            final Map<String, FieldType> schema, final List<String> currentKey) {
        final List<StageSpec.Derive.Column> cols = new ArrayList<>();
        final Set<String> seen = new LinkedHashSet<>();
        for (final JsonNode col : stage.path("columns")) {
            final String colId = reqText(col, "id", id);
            if (!seen.add(colId)) {
                throw new IllegalArgumentException(id + ": duplicate derived column '" + colId + "'");
            }
            if (currentKey.contains(colId)) {
                // A derive replaces the field but preserves the RecordKey, so overwriting a key
                // column would leave the row identity out of step with its declared key value.
                throw new IllegalArgumentException(
                        id + ": derived column '" + colId + "' overwrites a key column");
            }
            final FieldType type = deriveType(col.path("type").asText(""), id);
            cols.add(new StageSpec.Derive.Column(colId, type, reqText(col, "expr", id)));
            schema.put(colId, type);
        }
        return new StageSpec.Derive(cols);
    }

    /** A {@code join} stage, adding its selected right-table columns to {@code schema}. */
    private static StageSpec.Join join(final String id, final JsonNode stage,
            final Map<String, FieldType> schema, final List<String> currentKey,
            final Function<String, @Nullable Map<String, FieldType>> schemaOf) {
        final String right = reqText(stage, "right", id);
        final Map<String, FieldType> rightSchema = schemaOf.apply(right);
        if (rightSchema == null) {
            throw new IllegalArgumentException(id + ": unknown join table '" + right + "'");
        }
        final List<JoinOn> on = new ArrayList<>();
        stage.path("on").fields().forEachRemaining(
                e -> on.add(new JoinOn(e.getKey(), e.getValue().asText(""))));
        final Map<String, String> select = new LinkedHashMap<>();
        stage.path("select").fields().forEachRemaining(
                e -> select.put(e.getKey(), e.getValue().asText("")));
        // A join select must not (re)introduce a key column: the RecordKey stays the source's,
        // so the field would then carry a right-table value under the key's name (a project may
        // have dropped it from the schema, but it is still the logical key). currentKey is
        // reassignable in the caller, so it is passed in as the snapshot for the collision check.
        for (final String out : select.keySet()) {
            if (currentKey.contains(out)) {
                throw new IllegalArgumentException(
                        id + ": join select column '" + out + "' overwrites a key column");
            }
        }
        final StageSpec.Join join = new StageSpec.Join(right, on, select);
        select.forEach((out, rightColumn) -> schema.put(out, rightSchema.get(rightColumn)));
        return join;
    }

    /** An {@code aggregate} stage, replacing {@code schema} with its group-by and aggregate columns. */
    private static StageSpec.Aggregate aggregateStage(final String id, final JsonNode stage,
            final Map<String, FieldType> schema) {
        final List<String> groupBy = strings(stage.path("groupBy"));
        requireNoDuplicates(id, "group-by", groupBy);
        final List<AggregateSpec> aggregates = new ArrayList<>();
        // An aggregate output id must not collide with a group-by column (the runtime keys by
        // the group value, so the field would misrepresent that key column) nor another
        // aggregate id — seeding the seen-set with the group-by columns catches both.
        final Set<String> outputIds = new LinkedHashSet<>(groupBy);
        for (final JsonNode aggregate : stage.path("aggregates")) {
            final AggregateSpec aggregateSpec = aggregate(id, aggregate, schema);
            if (!outputIds.add(aggregateSpec.id())) {
                throw new IllegalArgumentException(id + ": aggregate output '" + aggregateSpec.id()
                        + "' collides with a group-by column or another aggregate");
            }
            aggregates.add(aggregateSpec);
        }
        final StageSpec.Aggregate stageSpec = new StageSpec.Aggregate(groupBy, aggregates);
        final Map<String, FieldType> aggregated = new LinkedHashMap<>();
        for (final String column : groupBy) {
            aggregated.put(column, require(schema, column, id));
        }
        for (final AggregateSpec aggregate : aggregates) {
            // An INDEXED aggregate publishes the input column's own type (it emits that
            // value unchanged) and carries no numeric AggregateType — `carrier(null)`
            // NPEs. This must stay identical to VirtualTablePipelineFactory's runtime
            // schema, since THIS is the client-visible one (#135).
            aggregated.put(aggregate.id(), aggregate.fn().isIndexed()
                    ? Objects.requireNonNull(aggregate.valueType(),
                            "AggregateSpec requires a valueType for an indexed aggregate")
                    : carrier(Objects.requireNonNull(aggregate.type(),
                            "AggregateSpec requires a type for every other aggregate")));
        }
        schema.clear();
        schema.putAll(aggregated);
        return stageSpec;
    }

    /** One aggregate, with its output carrier inferred from the {@code of} column's type (COUNT is int64). */
    private static AggregateSpec aggregate(final String id, final JsonNode node,
            final Map<String, FieldType> schema) {
        final String aggId = reqText(node, "id", id);
        final AggregateFn fn = aggregateFn(id, aggId, node);
        if (fn == AggregateFn.COUNT) {
            return AggregateSpec.count(aggId);
        }
        final String of = reqText(node, "of", id);
        final FieldType ofType = require(schema, of, id);
        if (fn.isIndexed()) {
            return indexed(id, aggId, node, fn, of, ofType, schema);
        }
        if (!node.path("by").asText("").isEmpty()) {
            throw new IllegalArgumentException(id + ": aggregate '" + aggId
                    + "' declares 'by', which is accepted only with 'last'");
        }
        final AggregateType type = switch (ofType) {
            case INT64 -> fn == AggregateFn.AVG ? AggregateType.DOUBLE : AggregateType.LONG;
            case FLOAT64 -> AggregateType.DOUBLE;
            case DECIMAL -> AggregateType.DECIMAL;
            default -> throw new IllegalArgumentException(id + ": aggregate '" + aggId + "' input '"
                    + of + "' is " + ofType + ", not numeric");
        };
        return AggregateSpec.of(aggId, fn, of, type);
    }

    /** An aggregate's {@code fn}, or a refusal naming it. */
    private static AggregateFn aggregateFn(final String id, final String aggId, final JsonNode node) {
        return switch (node.path("fn").asText("")) {
            case "sum" -> AggregateFn.SUM;
            case "count" -> AggregateFn.COUNT;
            case "avg" -> AggregateFn.AVG;
            case "last" -> AggregateFn.LAST;
            case "min" -> AggregateFn.MIN;
            case "max" -> AggregateFn.MAX;
            default -> throw new IllegalArgumentException(
                    id + ": aggregate '" + aggId + "' has an unknown fn '" + node.path("fn").asText("") + "'");
        };
    }

    /**
     * An indexed aggregate. Pass-through: the output carries the input column's own type, so ANY carrier
     * is legal (a {@code last} of a string status or a timestamp is as meaningful as of a number, #135).
     */
    private static AggregateSpec indexed(final String id, final String aggId, final JsonNode node,
            final AggregateFn fn, final String of, final FieldType ofType, final Map<String, FieldType> schema) {
        final String by = node.path("by").asText("");
        if (!by.isEmpty()) {
            if (fn != AggregateFn.LAST) {
                throw new IllegalArgumentException(id + ": aggregate '" + aggId
                        + "' declares 'by', which is accepted only with 'last'");
            }
            require(schema, by, id);   // must be a column in scope at this stage
        }
        return AggregateSpec.indexed(aggId, fn, of, by.isEmpty() ? null : by, ofType);
    }

    /** The tables a virtual table reads directly: its source (first-stage input) plus every join's right. */
    private static Set<String> inputTables(final JsonNode node) {
        final Set<String> inputs = new LinkedHashSet<>();
        final JsonNode pipeline = node.path("pipeline");
        final JsonNode head = pipeline.path(0);
        if ("union".equals(head.path("op").asText(""))) {
            inputs.addAll(strings(head.path("inputs"))); // a union head reads all of its merge inputs
        } else {
            final String source = head.path("input").asText("");
            if (!source.isEmpty()) {
                inputs.add(source);
            }
        }
        for (final JsonNode stage : pipeline) {
            // Only a join names a right input; a stray `right` on another op is not a dependency.
            if ("join".equals(stage.path("op").asText(""))) {
                final String right = stage.path("right").asText("");
                if (!right.isEmpty()) {
                    inputs.add(right);
                }
            }
        }
        return inputs;
    }

    /** A table's key columns: a source's declared key, or a resolved virtual input's key. */
    private static List<String> keyOf(final String table, final Map<String, List<String>> sourceKeys,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        if (sourceKeys.containsKey(table)) {
            return sourceKeys.get(table);
        }
        final VirtualTableCatalog.Compiled input = resolved.get(table);
        return input == null ? List.of() : input.key();
    }

    /** The pipeline's actual output key: the last aggregate's group-by, else the source table's key. */
    private static List<String> actualKey(final String sourceTable, final JsonNode pipeline,
            final Map<String, List<String>> sourceKeys,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        List<String> key = keyOf(sourceTable, sourceKeys, resolved);
        for (final JsonNode stage : pipeline) {
            if ("aggregate".equals(stage.path("op").asText(""))) {
                key = strings(stage.path("groupBy")); // an aggregate re-keys its output by the group-by
            }
        }
        return key;
    }

    /**
     * Every table this pipeline reads, transitively, that declares params.
     *
     * <p>Mirrors {@link #physicalClosure} because it answers the same question one layer up: not
     * "which sources feed this" but "does anything under it have a scope". A pipeline can touch a
     * scope without declaring one — a literal-pinned input, or an input param nothing maps — and
     * those are exactly the doors a refusal keyed on {@code params()} alone leaves open.
     */
    private static Set<String> scopedInputs(final Set<String> inputs,
            final Map<String, List<ScopeParam>> sourceParams,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        final Set<String> scoped = new LinkedHashSet<>();
        for (final String table : inputs) {
            if (!sourceParams.getOrDefault(table, List.of()).isEmpty()) {
                scoped.add(table);
            }
            final VirtualTableCatalog.Compiled input = resolved.get(table);
            if (input != null) {
                scoped.addAll(input.scopedInputs());
                if (!input.params().isEmpty()) {
                    scoped.add(table);
                }
            }
        }
        return scoped;
    }

    /** The physical (source) tables reached transitively through {@code inputs} (virtual inputs expand). */
    private static Set<String> physicalClosure(final Set<String> inputs,
            final Map<String, Map<String, FieldType>> sourceSchemas,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        final Set<String> closure = new LinkedHashSet<>();
        for (final String table : inputs) {
            if (sourceSchemas.containsKey(table)) {
                closure.add(table);
            } else if (resolved.containsKey(table)) {
                closure.addAll(resolved.get(table).physicalSourceClosure());
            }
        }
        return closure;
    }

    private static Map<String, FieldType> columns(final JsonNode columns) {
        final Map<String, FieldType> schema = new LinkedHashMap<>();
        for (final JsonNode column : columns) {
            final String id = column.path("id").asText("");
            if (!id.isEmpty()) {
                schema.put(id, fieldType(column.path("type").asText("")));
            }
        }
        return schema;
    }

    private static FieldType fieldType(final String type) {
        return switch (type) {
            case "string" -> FieldType.STRING;
            case "int64" -> FieldType.INT64;
            case "float64" -> FieldType.FLOAT64;
            case "decimal" -> FieldType.DECIMAL;
            case "bool" -> FieldType.BOOL;
            case "timestamp" -> FieldType.TIMESTAMP;
            case "enum" -> FieldType.ENUM;
            default -> FieldType.BYTES;
        };
    }

    /**
     * A derived column's declared carrier — only the types the factory's {@code convert()} can produce
     * (a {@code timestamp}/{@code enum}/{@code bytes}/unknown type is rejected here rather than defaulting
     * to {@code bytes} and slipping into the output when the expression is a constant {@code null}).
     */
    private static FieldType deriveType(final String type, final String context) {
        return switch (type) {
            case "int64" -> FieldType.INT64;
            case "float64" -> FieldType.FLOAT64;
            case "decimal" -> FieldType.DECIMAL;
            case "string" -> FieldType.STRING;
            case "bool" -> FieldType.BOOL;
            default -> throw new IllegalArgumentException(context + ": derived column type '" + type
                    + "' is not supported (int64/float64/decimal/string/bool)");
        };
    }

    private static FieldType carrier(final AggregateType type) {
        return switch (type) {
            case LONG -> FieldType.INT64;
            case DOUBLE -> FieldType.FLOAT64;
            case DECIMAL -> FieldType.DECIMAL;
        };
    }

    private static List<String> strings(final JsonNode array) {
        final List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.asText("")));
        return values;
    }

    private static String reqText(final JsonNode node, final String field, final String context) {
        final String value = node.path(field).asText("");
        if (value.isEmpty()) {
            throw new IllegalArgumentException(context + ": missing '" + field + "'");
        }
        return value;
    }

    private static FieldType require(final Map<String, FieldType> schema, final String column,
            final String context) {
        final FieldType type = schema.get(column);
        if (type == null) {
            throw new IllegalArgumentException(context + ": no such column '" + column + "'");
        }
        return type;
    }

    private static void requireNoDuplicates(final String context, final String what,
            final List<String> values) {
        if (Set.copyOf(values).size() != values.size()) {
            throw new IllegalArgumentException(context + ": duplicate " + what + " column in " + values);
        }
    }
}
