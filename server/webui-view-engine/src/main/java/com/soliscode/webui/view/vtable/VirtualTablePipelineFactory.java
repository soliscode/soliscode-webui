package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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
     * @param spec         the virtual table definition
     * @param tableSchemas column→type schema per input table (the source and every join's right table)
     * @param output       where the virtual table's deltas are emitted
     */
    public static OperatorPipeline build(final VirtualTableSpec spec,
            final Map<String, Map<String, FieldType>> tableSchemas, final OperatorSink output) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(tableSchemas, "tableSchemas");
        Objects.requireNonNull(output, "output");
        final Map<String, FieldType> schema =
                new LinkedHashMap<>(requireSchema(tableSchemas, spec.sourceTable()));
        final List<PipelineStage> stages = new ArrayList<>();
        for (final StageSpec stage : spec.pipeline()) {
            switch (stage) {
                case StageSpec.Filter filter -> {
                    final CelExpression predicate = CelExpression.compile(filter.expr(), schema);
                    stages.add(new PipelineStage.Single(new FilterOperator(predicate::evalBoolean)));
                }
                case StageSpec.Join join -> {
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
                    stages.add(new PipelineStage.Join(new JoinOperator(join.on(), join.select()), join.rightTable()));
                }
                case StageSpec.Derive derive -> {
                    final List<DerivedColumn> columns = new ArrayList<>();
                    for (final StageSpec.Derive.Column column : derive.columns()) {
                        final CelExpression expression = CelExpression.compile(column.expr(), schema);
                        final FieldType type = column.type();
                        columns.add(new DerivedColumn(column.id(), row -> convert(expression.eval(row), type)));
                    }
                    stages.add(new PipelineStage.Single(new DeriveOperator(columns)));
                    derive.columns().forEach(column -> schema.put(column.id(), column.type()));
                }
                case StageSpec.Aggregate aggregate -> {
                    for (final AggregateSpec aggregateSpec : aggregate.aggregates()) {
                        if (aggregateSpec.fn() != AggregateFn.COUNT) {
                            final FieldType ofType =
                                    requireColumn(schema, aggregateSpec.of(), "aggregate input");
                            if (!isNumeric(ofType)) {
                                throw new IllegalArgumentException("aggregate '" + aggregateSpec.id()
                                        + "' input '" + aggregateSpec.of() + "' is " + ofType + ", not numeric");
                            }
                        }
                    }
                    stages.add(new PipelineStage.Single(
                            new AggregateOperator(aggregate.groupBy(), aggregate.aggregates())));
                    // The aggregate's output is a fresh table; replace the in-flight schema in place
                    // (keep the same map reference so the capturing lambdas above stay valid).
                    final Map<String, FieldType> aggregated = aggregateSchema(aggregate, schema);
                    schema.clear();
                    schema.putAll(aggregated);
                }
            }
        }
        return new OperatorPipeline(spec.sourceTable(), stages, output);
    }

    /** The output schema of an aggregate: its group-by columns plus one column per aggregate. */
    private static Map<String, FieldType> aggregateSchema(final StageSpec.Aggregate aggregate,
            final Map<String, FieldType> inputSchema) {
        final Map<String, FieldType> output = new LinkedHashMap<>();
        for (final String column : aggregate.groupBy()) {
            output.put(column, requireColumn(inputSchema, column, "group-by"));
        }
        for (final AggregateSpec spec : aggregate.aggregates()) {
            output.put(spec.id(), carrier(spec.type()));
        }
        return output;
    }

    /** Convert a CEL result to the declared carrier type (CEL evaluates decimals as double). */
    private static Object convert(final Object celResult, final FieldType type) {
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
