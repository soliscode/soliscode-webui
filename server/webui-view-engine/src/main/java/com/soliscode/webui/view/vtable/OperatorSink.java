/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import com.soliscode.webui.common.record.RecordDelta;

/** Where an {@link Operator} emits its output deltas — the next operator in the DAG, or the publisher. */
@FunctionalInterface
public interface OperatorSink {

    /**
     * Accept one output delta.
     *
     * @param delta an operator's output delta, or a source-table delta entering a pipeline's input port
     */
    void emit(RecordDelta delta);
}
