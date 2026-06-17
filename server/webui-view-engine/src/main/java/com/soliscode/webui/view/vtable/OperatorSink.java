package com.soliscode.webui.view.vtable;

import com.soliscode.webui.common.record.RecordDelta;

/** Where an {@link Operator} emits its output deltas — the next operator in the DAG, or the publisher. */
@FunctionalInterface
public interface OperatorSink {

    void emit(RecordDelta delta);
}
