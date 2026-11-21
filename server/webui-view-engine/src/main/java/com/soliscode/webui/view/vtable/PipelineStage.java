/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.List;
import java.util.Objects;

/**
 * One stage of a virtual table's operator pipeline (doc 06 §Virtual table model). Most operators are
 * single-input chain nodes ({@link Single}); a {@link Join} additionally pulls in a named right table as
 * its lookup side. The {@link OperatorPipeline} wires the stages into the evaluation DAG.
 */
public sealed interface PipelineStage permits PipelineStage.Single, PipelineStage.Join, PipelineStage.Union {

    /**
     * A single-input operator (filter, project, derive, aggregate) in the chain.
     *
     * @param operator the operator the previous stage's output feeds
     */
    record Single(Operator operator) implements PipelineStage {
        /** Rejects a null operator. */
        public Single {
            Objects.requireNonNull(operator, "operator");
        }
    }

    /**
     * A stream-table join whose right (lookup) side is fed by the table {@code rightTable}.
     *
     * @param join       the operator; the previous stage's output feeds its left side
     * @param rightTable the source table that feeds its right side
     */
    record Join(JoinOperator join, String rightTable) implements PipelineStage {
        /**
         * Validates the components.
         *
         * @throws IllegalArgumentException if {@code rightTable} is blank
         */
        public Join {
            Objects.requireNonNull(join, "join");
            Objects.requireNonNull(rightTable, "rightTable");
            if (rightTable.isBlank()) {
                throw new IllegalArgumentException("join rightTable must not be blank");
            }
        }
    }

    /**
     * A head-only schema-aligned merge. Input 0 is the chain head (the source table); each of
     * {@code additionalInputs} feeds a further input port, so precedence is: head, then additional in order.
     *
     * @param union            the operator; the previous stage's output feeds its input 0
     * @param additionalInputs the source tables that feed inputs 1..N, in precedence order
     */
    record Union(UnionOperator union, List<String> additionalInputs) implements PipelineStage {
        /**
         * Validates the components.
         *
         * @throws IllegalArgumentException if {@code additionalInputs} is empty
         */
        public Union {
            Objects.requireNonNull(union, "union");
            additionalInputs = List.copyOf(Objects.requireNonNull(additionalInputs, "additionalInputs"));
            if (additionalInputs.isEmpty()) {
                throw new IllegalArgumentException("union needs at least one additional input beyond the head");
            }
        }
    }
}
