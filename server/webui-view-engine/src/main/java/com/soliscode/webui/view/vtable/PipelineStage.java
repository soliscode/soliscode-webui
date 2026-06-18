package com.soliscode.webui.view.vtable;

import java.util.Objects;

/**
 * One stage of a virtual table's operator pipeline (doc 06 §Virtual table model). Most operators are
 * single-input chain nodes ({@link Single}); a {@link Join} additionally pulls in a named right table as
 * its lookup side. The {@link OperatorPipeline} wires the stages into the evaluation DAG.
 */
public sealed interface PipelineStage permits PipelineStage.Single, PipelineStage.Join {

    /** A single-input operator (filter, project, derive, aggregate) in the chain. */
    record Single(Operator operator) implements PipelineStage {
        public Single {
            Objects.requireNonNull(operator, "operator");
        }
    }

    /** A stream-table join whose right (lookup) side is fed by the table {@code rightTable}. */
    record Join(JoinOperator join, String rightTable) implements PipelineStage {
        public Join {
            Objects.requireNonNull(join, "join");
            Objects.requireNonNull(rightTable, "rightTable");
            if (rightTable.isBlank()) {
                throw new IllegalArgumentException("join rightTable must not be blank");
            }
        }
    }
}
