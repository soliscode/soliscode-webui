/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldType;

/**
 * The metadata description of one pipeline stage of a virtual table (doc 07 §Tables — the {@code pipeline}
 * array). The {@link VirtualTablePipelineFactory} turns these into wired {@link PipelineStage}s, compiling the
 * CEL expressions against the schema in force at each stage.
 */
public sealed interface StageSpec
        permits StageSpec.Filter, StageSpec.Project, StageSpec.Join, StageSpec.Derive, StageSpec.Aggregate,
                StageSpec.Union {

    /**
     * {@code {op: filter, expr}} — keep rows where the CEL predicate holds.
     *
     * @param expr the CEL predicate, which must type-check as boolean
     */
    record Filter(String expr) implements StageSpec {
        /** Rejects a null expression. */
        public Filter {
            Objects.requireNonNull(expr, "expr");
        }
    }

    /**
     * {@code {op: project, columns}} — narrow each row to the named columns (keys preserved).
     *
     * @param columns the columns kept, in output order
     */
    record Project(List<String> columns) implements StageSpec {
        /**
         * Validates and copies the columns.
         *
         * @throws IllegalArgumentException if {@code columns} is empty
         */
        public Project {
            columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
            if (columns.isEmpty()) {
                throw new IllegalArgumentException("project must select at least one column");
            }
        }
    }

    /**
     * {@code {op: join, right, on, select}} — enrich with columns from a right table (left-outer).
     *
     * @param rightTable the source table looked up on the right side
     * @param on         the equality pairs that form the join key
     * @param select     the right columns added to each matched row, as output column → right column
     */
    record Join(String rightTable, List<JoinOn> on, Map<String, String> select) implements StageSpec {
        /** Validates the components and copies {@code on} and {@code select}. */
        public Join {
            Objects.requireNonNull(rightTable, "rightTable");
            on = List.copyOf(Objects.requireNonNull(on, "on"));
            select = Map.copyOf(Objects.requireNonNull(select, "select"));
        }
    }

    /**
     * {@code {op: derive, columns}} — add computed columns (CEL) with declared output types.
     *
     * @param columns the computed columns
     */
    record Derive(List<Column> columns) implements StageSpec {
        /** Validates and copies the columns. */
        public Derive {
            columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
        }

        /**
         * One derived column: its id, declared output type, and CEL expression.
         *
         * @param id   the output column; it replaces an input column of the same id
         * @param type the declared carrier, which the expression's result type must fit
         * @param expr the CEL expression, evaluated against the stage's input row
         */
        public record Column(String id, FieldType type, String expr) {
            /** Validates the components. */
            public Column {
                Objects.requireNonNull(id, "id");
                Objects.requireNonNull(type, "type");
                Objects.requireNonNull(expr, "expr");
            }
        }
    }

    /**
     * {@code {op: aggregate, groupBy, aggregates}} — group-by with incremental aggregates.
     *
     * @param groupBy    the columns whose values key each output group row
     * @param aggregates the aggregate columns each group row carries
     */
    record Aggregate(List<String> groupBy, List<AggregateSpec> aggregates) implements StageSpec {
        /** Validates and copies the lists. */
        public Aggregate {
            groupBy = List.copyOf(Objects.requireNonNull(groupBy, "groupBy"));
            aggregates = List.copyOf(Objects.requireNonNull(aggregates, "aggregates"));
        }
    }

    /**
     * {@code {op: union, inputs}} — a head-only schema-aligned merge of {@code inputs} (all sharing the same
     * columns/types and key). {@code inputs} is the precedence order: on a key present in more than one input,
     * the earliest input wins. {@code inputs[0]} is the pipeline's source table.
     *
     * @param inputs the merged source tables, in precedence order
     */
    record Union(List<String> inputs) implements StageSpec {
        /**
         * Validates and copies the inputs.
         *
         * @throws IllegalArgumentException if there are fewer than two inputs, or one repeats
         */
        public Union {
            inputs = List.copyOf(Objects.requireNonNull(inputs, "inputs"));
            if (inputs.size() < 2) {
                throw new IllegalArgumentException("union must merge at least two inputs");
            }
            if (inputs.stream().distinct().count() != inputs.size()) {
                // A repeated input would wire the same table to two precedence slots (a double-route).
                throw new IllegalArgumentException("union inputs must be distinct: " + inputs);
            }
        }
    }
}
