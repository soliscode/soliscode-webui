/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import com.soliscode.webui.common.record.RecordDelta;

/**
 * One node in a virtual table's incremental evaluation DAG (doc 06 §Virtual table model). An operator
 * consumes a keyed {@link RecordDelta} stream from its input table and emits the keyed delta stream of
 * its output table, maintaining only the state it needs. Operators are pure per record (no wall-clock
 * dependence in Phase 1), so replaying the same input deltas yields the same output deltas.
 *
 * <p>Single-input operators (filter, project, derive, aggregate) extend {@link SingleInputOperator}. The
 * multi-input operators ({@link JoinOperator}, {@link UnionOperator}) do not implement this interface:
 * each takes its inputs through its own per-input methods. Implementations are not thread-safe; the View
 * Engine evaluates a virtual table on a single thread.
 */
public interface Operator {

    /**
     * Apply one input delta, emitting any resulting output deltas to {@code out}.
     *
     * @param input the change to the operator's input table
     * @param out   receives the resulting output deltas
     */
    void apply(RecordDelta input, OperatorSink out);
}
