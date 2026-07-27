package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.FieldType;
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

    /** Compile every {@code type: virtual} table under {@code root.tables[]} into a resolved catalog. */
    public static VirtualTableCatalog parse(final JsonNode root) {
        final Map<String, Map<String, FieldType>> sourceSchemas = new LinkedHashMap<>();
        final Map<String, JsonNode> virtualNodes = new LinkedHashMap<>();
        for (final JsonNode table : root.path("tables")) {
            final String id = table.path("id").asText("");
            if (id.isEmpty()) {
                continue;
            }
            switch (table.path("type").asText("")) {
                case "source" -> sourceSchemas.put(id, columns(table.path("columns")));
                case "virtual" -> virtualNodes.put(id, table);
                default -> { /* other table kinds are not this parser's concern */ }
            }
        }

        final Map<String, VirtualTableCatalog.Compiled> resolved = new LinkedHashMap<>();
        final Set<String> pending = new LinkedHashSet<>(virtualNodes.keySet());
        boolean progressed = true;
        while (!pending.isEmpty() && progressed) {
            progressed = false;
            for (final Iterator<String> it = pending.iterator(); it.hasNext();) {
                final String id = it.next();
                final Set<String> inputs = inputTables(virtualNodes.get(id));
                final boolean ready = inputs.stream()
                        .allMatch(t -> sourceSchemas.containsKey(t) || resolved.containsKey(t));
                if (!ready) {
                    continue; // an input is not resolved yet — try again on the next pass
                }
                resolved.put(id, compile(id, virtualNodes.get(id), sourceSchemas, resolved));
                it.remove();
                progressed = true;
            }
        }
        if (!pending.isEmpty()) {
            throw new IllegalArgumentException(
                    "virtual tables cannot be resolved (a cycle or an unknown input): " + pending);
        }
        return new VirtualTableCatalog(sourceSchemas, resolved);
    }

    private static VirtualTableCatalog.Compiled compile(final String id, final JsonNode node,
            final Map<String, Map<String, FieldType>> sourceSchemas,
            final Map<String, VirtualTableCatalog.Compiled> resolved) {
        final JsonNode pipeline = node.path("pipeline");
        final String sourceTable = pipeline.path(0).path("input").asText("");
        if (sourceTable.isEmpty()) {
            throw new IllegalArgumentException(id + ": the first pipeline stage must declare an 'input'");
        }
        final Function<String, Map<String, FieldType>> schemaOf = table -> {
            if (sourceSchemas.containsKey(table)) {
                return sourceSchemas.get(table);
            }
            final VirtualTableCatalog.Compiled input = resolved.get(table);
            return input == null ? null : input.outputSchema();
        };
        final Map<String, FieldType> sourceSchema = schemaOf.apply(sourceTable);
        if (sourceSchema == null) {
            throw new IllegalArgumentException(id + ": unknown source table '" + sourceTable + "'");
        }

        final List<StageSpec> stages = parsePipeline(id, pipeline, sourceSchema, schemaOf);
        final VirtualTableSpec spec = new VirtualTableSpec(id, sourceTable, stages);

        final Set<String> inputs = inputTables(node);
        final Map<String, Map<String, FieldType>> inputSchemas = new LinkedHashMap<>();
        for (final String input : inputs) {
            final Map<String, FieldType> schema = schemaOf.apply(input);
            if (schema == null) {
                throw new IllegalArgumentException(id + ": unknown input table '" + input + "'");
            }
            inputSchemas.put(input, schema);
        }
        // The factory is the authoritative type-check: a bad expression / mistyped join / non-numeric
        // aggregate throws here, so a broken pipeline never enters the catalog. It also reports the output.
        final Map<String, FieldType> outputSchema =
                VirtualTablePipelineFactory.compile(spec, inputSchemas, NO_OUTPUT).outputSchema();
        final List<String> key = strings(node.path("key"));
        for (final String keyColumn : key) {
            if (!outputSchema.containsKey(keyColumn)) {
                throw new IllegalArgumentException(
                        id + ": declared key column '" + keyColumn + "' is not in the output schema");
            }
        }
        return new VirtualTableCatalog.Compiled(spec, outputSchema, key, inputs,
                physicalClosure(inputs, sourceSchemas, resolved));
    }

    /**
     * Parse the pipeline stages, threading the {@code column → type} schema through each stage exactly as
     * {@link VirtualTablePipelineFactory} does — needed to infer an aggregate's carrier from its {@code of}
     * column's type at the point the aggregate runs (after any upstream project/join/derive).
     */
    private static List<StageSpec> parsePipeline(final String id, final JsonNode pipeline,
            final Map<String, FieldType> sourceSchema,
            final Function<String, Map<String, FieldType>> schemaOf) {
        final Map<String, FieldType> schema = new LinkedHashMap<>(sourceSchema);
        final List<StageSpec> stages = new ArrayList<>();
        for (int i = 0; i < pipeline.size(); i++) {
            final JsonNode stage = pipeline.get(i);
            if (i > 0 && !stage.path("input").asText("").isEmpty()) {
                throw new IllegalArgumentException(
                        id + ": only the first pipeline stage may declare 'input'");
            }
            switch (stage.path("op").asText("")) {
                case "filter" -> stages.add(new StageSpec.Filter(reqText(stage, "expr", id)));
                case "project" -> {
                    final List<String> cols = strings(stage.path("columns"));
                    stages.add(new StageSpec.Project(cols));
                    final Map<String, FieldType> narrowed = new LinkedHashMap<>();
                    for (final String col : cols) {
                        narrowed.put(col, require(schema, col, id));
                    }
                    schema.clear();
                    schema.putAll(narrowed);
                }
                case "derive" -> {
                    final List<StageSpec.Derive.Column> cols = new ArrayList<>();
                    for (final JsonNode col : stage.path("columns")) {
                        final FieldType type = fieldType(col.path("type").asText(""));
                        cols.add(new StageSpec.Derive.Column(
                                reqText(col, "id", id), type, reqText(col, "expr", id)));
                        schema.put(col.path("id").asText(""), type);
                    }
                    stages.add(new StageSpec.Derive(cols));
                }
                case "join" -> {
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
                    stages.add(new StageSpec.Join(right, on, select));
                    select.forEach((out, rightColumn) -> schema.put(out, rightSchema.get(rightColumn)));
                }
                case "aggregate" -> {
                    final List<String> groupBy = strings(stage.path("groupBy"));
                    final List<AggregateSpec> aggregates = new ArrayList<>();
                    for (final JsonNode aggregate : stage.path("aggregates")) {
                        aggregates.add(aggregate(id, aggregate, schema));
                    }
                    stages.add(new StageSpec.Aggregate(groupBy, aggregates));
                    final Map<String, FieldType> aggregated = new LinkedHashMap<>();
                    for (final String column : groupBy) {
                        aggregated.put(column, require(schema, column, id));
                    }
                    for (final AggregateSpec aggregate : aggregates) {
                        aggregated.put(aggregate.id(), carrier(aggregate.type()));
                    }
                    schema.clear();
                    schema.putAll(aggregated);
                }
                default -> throw new IllegalArgumentException(
                        id + ": unsupported pipeline op '" + stage.path("op").asText("") + "'");
            }
        }
        return stages;
    }

    /** One aggregate, with its output carrier inferred from the {@code of} column's type (COUNT is int64). */
    private static AggregateSpec aggregate(final String id, final JsonNode node,
            final Map<String, FieldType> schema) {
        final String aggId = reqText(node, "id", id);
        final AggregateFn fn = switch (node.path("fn").asText("")) {
            case "sum" -> AggregateFn.SUM;
            case "count" -> AggregateFn.COUNT;
            case "avg" -> AggregateFn.AVG;
            default -> throw new IllegalArgumentException(
                    id + ": aggregate '" + aggId + "' has an unknown fn '" + node.path("fn").asText("") + "'");
        };
        if (fn == AggregateFn.COUNT) {
            return AggregateSpec.count(aggId);
        }
        final String of = reqText(node, "of", id);
        final FieldType ofType = require(schema, of, id);
        final AggregateType type = switch (ofType) {
            case INT64 -> fn == AggregateFn.AVG ? AggregateType.DOUBLE : AggregateType.LONG;
            case FLOAT64 -> AggregateType.DOUBLE;
            case DECIMAL -> AggregateType.DECIMAL;
            default -> throw new IllegalArgumentException(id + ": aggregate '" + aggId + "' input '"
                    + of + "' is " + ofType + ", not numeric");
        };
        return AggregateSpec.of(aggId, fn, of, type);
    }

    /** The tables a virtual table reads directly: its source (first-stage input) plus every join's right. */
    private static Set<String> inputTables(final JsonNode node) {
        final Set<String> inputs = new LinkedHashSet<>();
        final JsonNode pipeline = node.path("pipeline");
        final String source = pipeline.path(0).path("input").asText("");
        if (!source.isEmpty()) {
            inputs.add(source);
        }
        for (final JsonNode stage : pipeline) {
            final String right = stage.path("right").asText("");
            if (!right.isEmpty()) {
                inputs.add(right);
            }
        }
        return inputs;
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
}
