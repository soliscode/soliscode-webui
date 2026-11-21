/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldType;

/**
 * Builds a runnable {@link OperatorPipeline} from a {@link VirtualTableSpec} and the schemas of its input
 * tables (doc 06/07). It walks the stages, compiling each filter/derive CEL expression against the schema
 * <em>in force at that point</em> (the source columns, plus columns added by upstream joins and derives),
 * and threads that schema forward so later stages and the output type are known. Derived results are
 * converted from CEL's value to the column's declared carrier type.
 */
public final class VirtualTablePipelineFactory {

    private VirtualTablePipelineFactory() {
    }

    /**
     * A compiled pipeline: the runnable {@link OperatorPipeline} plus the virtual table's final output
     * {@code column → type} schema (needed to serve SUBSCRIBED and to type a downstream virtual table that
     * reads this one).
     *
     * @param pipeline     the wired, runnable pipeline
     * @param outputSchema the virtual table's output columns and their types, in column order (copied,
     *                     unmodifiable)
     */
    public record CompiledPipeline(OperatorPipeline pipeline, Map<String, FieldType> outputSchema) {
        /** Validates the components and copies the schema, keeping its column order. */
        public CompiledPipeline {
            Objects.requireNonNull(pipeline, "pipeline");
            // Preserve column order (project/aggregate build an ordered schema; SUBSCRIBED is ordered) — a
            // LinkedHashMap copy, unlike Map.copyOf, keeps insertion order.
            outputSchema = Collections.unmodifiableMap(
                    new LinkedHashMap<>(Objects.requireNonNull(outputSchema, "outputSchema")));
        }
    }

    /**
     * Builds a virtual table's operator pipeline, without its output schema (see {@link #compile}).
     *
     * @param spec         the virtual table definition
     * @param tableSchemas column→type schema per input table (the source and every join's right table)
     * @param output       where the virtual table's deltas are emitted
     * @return the runnable pipeline
     * @throws IllegalArgumentException if the definition fails a static check, as for {@link #compile}
     */
    public static OperatorPipeline build(final VirtualTableSpec spec,
            final Map<String, Map<String, FieldType>> tableSchemas, final OperatorSink output) {
        return compile(spec, tableSchemas, output).pipeline();
    }

    /**
     * Compile {@code spec} into a runnable pipeline AND report its output schema, performing all static
     * type-checks up front (CEL parse/type errors, a non-boolean filter, a derived column whose result
     * can't fit its declared carrier, join-key type mismatch, a non-numeric aggregate input, missing
     * columns) — so a type-broken definition fails here, at construction, rather than on the first row.
     *
     * @param spec         the virtual table definition
     * @param tableSchemas column→type schema per input table (the source and every join's right table)
     * @param output       where the virtual table's deltas are emitted
     * @return the runnable pipeline and the virtual table's output schema
     * @throws IllegalArgumentException if a referenced table or column is missing, or the definition fails
     *         a static check: those above, a column id that is not a usable CEL identifier where an
     *         expression is compiled, a union that is not the head stage or whose {@code inputs[0]} is
     *         not the source table, a union input whose schema differs, a join select column that collides
     *         with an existing one, a blank derived column id, or an empty join, derive or aggregate
     */
    public static CompiledPipeline compile(final VirtualTableSpec spec,
            final Map<String, Map<String, FieldType>> tableSchemas, final OperatorSink output) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(tableSchemas, "tableSchemas");
        Objects.requireNonNull(output, "output");
        final Map<String, FieldType> schema =
                new LinkedHashMap<>(requireSchema(tableSchemas, spec.sourceTable()));
        final List<PipelineStage> stages = new ArrayList<>();
        for (int i = 0; i < spec.pipeline().size(); i++) {
            final StageSpec stage = spec.pipeline().get(i);
            final int stageIndex = i;
            stages.add(switch (stage) {
                case StageSpec.Filter filter -> filterStage(filter, schema);
                case StageSpec.Project project -> projectStage(project, schema);
                case StageSpec.Join join -> joinStage(join, tableSchemas, schema);
                case StageSpec.Derive derive -> deriveStage(derive, schema);
                case StageSpec.Aggregate aggregate -> aggregateStage(aggregate, schema);
                case StageSpec.Union union -> unionStage(union, stageIndex, spec, tableSchemas, schema);
            });
        }
        return new CompiledPipeline(new OperatorPipeline(spec.sourceTable(), stages, output), schema);
    }

    /** A filter stage: its CEL predicate, compiled against the schema in force, must be boolean. */
    private static PipelineStage filterStage(final StageSpec.Filter filter, final Map<String, FieldType> schema) {
        final CelExpression predicate = CelExpression.compile(filter.expr(), schema);
        if (predicate.resultKind() != CelExpression.ResultKind.BOOL) {
            throw new IllegalArgumentException("filter expression must be boolean, but \""
                    + filter.expr() + "\" is " + predicate.resultKind());
        }
        return new PipelineStage.Single(new FilterOperator(predicate::evalBoolean));
    }

    /** A project stage; it narrows {@code schema} to exactly the selected columns (order preserved). */
    private static PipelineStage projectStage(final StageSpec.Project project, final Map<String, FieldType> schema) {
        final Map<String, FieldType> narrowed = new LinkedHashMap<>();
        for (final String column : project.columns()) {
            narrowed.put(column, requireColumn(schema, column, "project input"));
        }
        final PipelineStage stage = new PipelineStage.Single(new ProjectOperator(project.columns()));
        // The projection narrows the schema to exactly the selected columns (order preserved).
        schema.clear();
        schema.putAll(narrowed);
        return stage;
    }

    /** A join stage: its key pairs must agree in type; its selected right columns are added to {@code schema}. */
    private static PipelineStage joinStage(final StageSpec.Join join,
            final Map<String, Map<String, FieldType>> tableSchemas, final Map<String, FieldType> schema) {
        final Map<String, FieldType> rightSchema = requireSchema(tableSchemas, join.rightTable());
        for (final JoinOn pair : join.on()) {
            final FieldType leftType = requireColumn(schema, pair.leftColumn(), "left input");
            final FieldType rightType =
                    requireColumn(rightSchema, pair.rightColumn(), join.rightTable());
            if (leftType != rightType) {
                throw new IllegalArgumentException("join key type mismatch: left '"
                        + pair.leftColumn() + "' is " + leftType + " but right '"
                        + pair.rightColumn() + "' is " + rightType);
            }
        }
        join.select().forEach((outColumn, rightColumn) -> {
            if (schema.containsKey(outColumn)) {
                throw new IllegalArgumentException(
                        "join select column '" + outColumn + "' collides with an existing column");
            }
            schema.put(outColumn, requireColumn(rightSchema, rightColumn, join.rightTable()));
        });
        return new PipelineStage.Join(new JoinOperator(join.on(), join.select()), join.rightTable());
    }

    /** A derive stage: each column's CEL result must fit its carrier; the columns are added to {@code schema}. */
    private static PipelineStage deriveStage(final StageSpec.Derive derive, final Map<String, FieldType> schema) {
        final List<DerivedColumn> columns = new ArrayList<>();
        for (final StageSpec.Derive.Column column : derive.columns()) {
            final CelExpression expression = CelExpression.compile(column.expr(), schema);
            final FieldType type = column.type();
            requireDerivable(column.id(), expression.resultKind(), type);
            columns.add(new DerivedColumn(column.id(), row -> convert(expression.eval(row), type)));
        }
        final PipelineStage stage = new PipelineStage.Single(new DeriveOperator(columns));
        derive.columns().forEach(column -> schema.put(column.id(), column.type()));
        return stage;
    }

    /** An aggregate stage: its inputs are checked, and {@code schema} becomes the aggregate's output. */
    private static PipelineStage aggregateStage(final StageSpec.Aggregate aggregate,
            final Map<String, FieldType> schema) {
        for (final AggregateSpec aggregateSpec : aggregate.aggregates()) {
            if (aggregateSpec.fn() == AggregateFn.COUNT) {
                continue;
            }
            final FieldType ofType =
                    requireColumn(schema, aggregateSpec.of(), "aggregate input");
            // Indexed fns PASS THE VALUE THROUGH, so any carrier is legal — only the
            // additive fns compute a number and need a numeric input (#135).
            if (!aggregateSpec.fn().isIndexed() && !isNumeric(ofType)) {
                throw new IllegalArgumentException("aggregate '" + aggregateSpec.id()
                        + "' input '" + aggregateSpec.of() + "' is " + ofType + ", not numeric");
            }
            final String orderColumn = aggregateSpec.orderColumn();
            if (orderColumn != null && !orderColumn.equals(aggregateSpec.of())) {
                requireColumn(schema, orderColumn, "aggregate 'by'");
            }
        }
        final PipelineStage stage = new PipelineStage.Single(
                new AggregateOperator(aggregate.groupBy(), aggregate.aggregates()));
        // The aggregate's output is a fresh table; replace the in-flight schema in place
        // (keep the same map reference so the capturing lambdas above stay valid).
        final Map<String, FieldType> aggregated = aggregateSchema(aggregate, schema);
        schema.clear();
        schema.putAll(aggregated);
        return stage;
    }

    /**
     * A union stage: the head stage, whose {@code inputs[0]} is the source table and whose every other
     * input has its schema; {@code schema} is unchanged (the merged output keeps {@code inputs[0]}'s).
     */
    private static PipelineStage unionStage(final StageSpec.Union union, final int stageIndex,
            final VirtualTableSpec spec, final Map<String, Map<String, FieldType>> tableSchemas,
            final Map<String, FieldType> schema) {
        if (stageIndex != 0) {
            throw new IllegalArgumentException("union must be the head (first) stage of the pipeline");
        }
        // inputs[0] IS the pipeline source head (they must agree — the head port is wired to input 0).
        final List<String> inputs = union.inputs();
        if (!inputs.get(0).equals(spec.sourceTable())) {
            throw new IllegalArgumentException("union inputs[0] '" + inputs.get(0)
                    + "' must be the pipeline source table '" + spec.sourceTable() + "'");
        }
        // Its schema is already in `schema`; every other input must be schema-aligned (same columns
        // + types). The merged output keeps inputs[0]'s schema, so `schema` is unchanged. Key
        // alignment is validated upstream (the parser has the per-table keys, the factory does not).
        for (int k = 1; k < inputs.size(); k++) {
            final Map<String, FieldType> inputSchema = requireSchema(tableSchemas, inputs.get(k));
            if (!inputSchema.equals(schema)) {
                throw new IllegalArgumentException("union input '" + inputs.get(k)
                        + "' is not schema-aligned with '" + inputs.get(0) + "'");
            }
        }
        return new PipelineStage.Union(new UnionOperator(), inputs.subList(1, inputs.size()));
    }

    /**
     * Verify a derived column's CEL result kind can convert to its declared carrier (mirrors {@link
     * #convert}'s casts, so a mismatch fails here at construction rather than with a ClassCastException on
     * the first row): INT64←int, FLOAT64←double, DECIMAL←int/double, STRING←string, BOOL←bool.
     */
    private static void requireDerivable(final String columnId, final CelExpression.ResultKind kind,
            final FieldType carrier) {
        if (kind == CelExpression.ResultKind.NULL) {
            return; // convert() yields null for any carrier (the derived value is then omitted from the row)
        }
        final boolean ok = switch (carrier) {
            case INT64 -> kind == CelExpression.ResultKind.INT;
            case FLOAT64 -> kind == CelExpression.ResultKind.DOUBLE;
            case DECIMAL -> kind == CelExpression.ResultKind.INT || kind == CelExpression.ResultKind.DOUBLE;
            case STRING -> kind == CelExpression.ResultKind.STRING;
            case BOOL -> kind == CelExpression.ResultKind.BOOL;
            default -> false;
        };
        if (!ok) {
            throw new IllegalArgumentException("derived column '" + columnId + "' declares type " + carrier
                    + " but its expression yields " + kind);
        }
    }

    /** The output schema of an aggregate: its group-by columns plus one column per aggregate. */
    private static Map<String, FieldType> aggregateSchema(final StageSpec.Aggregate aggregate,
            final Map<String, FieldType> inputSchema) {
        final Map<String, FieldType> output = new LinkedHashMap<>();
        for (final String column : aggregate.groupBy()) {
            output.put(column, requireColumn(inputSchema, column, "group-by"));
        }
        for (final AggregateSpec spec : aggregate.aggregates()) {
            // An indexed aggregate publishes the INPUT column's own type — it emits that value
            // unchanged — while an additive one publishes its declared numeric carrier.
            // AggregateSpec's constructor requires the one this branch reads.
            output.put(spec.id(), spec.fn().isIndexed()
                    ? Objects.requireNonNull(spec.valueType(), "an indexed aggregate has a valueType")
                    : carrier(Objects.requireNonNull(spec.type(), "an additive aggregate has a type")));
        }
        return output;
    }

    /** Convert a CEL result to the declared carrier type (CEL evaluates decimals as double). */
    private static @Nullable Object convert(final @Nullable Object celResult, final FieldType type) {
        if (celResult == null) {
            return null;
        }
        return switch (type) {
            case INT64 -> (Long) celResult;
            case FLOAT64 -> (Double) celResult;
            case DECIMAL -> celResult instanceof final Long l ? BigDecimal.valueOf(l)
                    : BigDecimal.valueOf((Double) celResult);
            case STRING -> (String) celResult;
            case BOOL -> (Boolean) celResult;
            default -> throw new IllegalArgumentException("unsupported derived column type: " + type);
        };
    }

    private static boolean isNumeric(final FieldType type) {
        return type == FieldType.INT64 || type == FieldType.FLOAT64 || type == FieldType.DECIMAL;
    }

    private static FieldType carrier(final AggregateType type) {
        return switch (type) {
            case LONG -> FieldType.INT64;
            case DOUBLE -> FieldType.FLOAT64;
            case DECIMAL -> FieldType.DECIMAL;
        };
    }

    private static Map<String, FieldType> requireSchema(final Map<String, Map<String, FieldType>> schemas,
            final String table) {
        final Map<String, FieldType> schema = schemas.get(table);
        if (schema == null) {
            throw new IllegalArgumentException("no schema provided for table '" + table + "'");
        }
        return schema;
    }

    private static FieldType requireColumn(final Map<String, FieldType> schema, final String column,
            final String table) {
        final FieldType type = schema.get(column);
        if (type == null) {
            throw new IllegalArgumentException("table '" + table + "' has no column '" + column + "'");
        }
        return type;
    }
}
