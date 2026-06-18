package com.soliscode.webui.view.vtable;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.soliscode.webui.common.record.RecordDelta;

/**
 * Runs a virtual table's operator pipeline as an incremental DAG (doc 06 §Virtual table model). The
 * stages form a chain from the {@code leftSourceTable} through each operator to the output sink; a
 * {@link PipelineStage.Join} stage additionally consumes its right table. Source-table deltas enter via
 * {@link #apply(String, RecordDelta)}, which routes by table id to the chain head (the left source) or to
 * the matching join's right input; the resulting virtual-table deltas flow to the output sink.
 *
 * <p>The wiring is built once, back to front: each stage's emit target is the next stage's input, so a
 * delta threads the whole chain synchronously. Not thread-safe — the View Engine evaluates one virtual
 * table on a single thread (a right-table delta and a left delta are serialized by the caller).
 */
public final class OperatorPipeline {

    private final String leftSourceTable;
    private final OperatorSink leftInput;
    private final Map<String, OperatorSink> rightInputs;
    private final Set<String> inputTables;

    public OperatorPipeline(final String sourceTable, final List<PipelineStage> stages,
            final OperatorSink output) {
        this.leftSourceTable = Objects.requireNonNull(sourceTable, "sourceTable");
        Objects.requireNonNull(stages, "stages");
        Objects.requireNonNull(output, "output");
        final Map<String, OperatorSink> rights = new HashMap<>();
        OperatorSink downstream = output;
        // Wire back to front: the last stage emits to the output; each earlier stage emits to the next.
        for (int i = stages.size() - 1; i >= 0; i--) {
            final OperatorSink next = downstream;
            downstream = switch (stages.get(i)) {
                case PipelineStage.Single single -> (RecordDelta delta) -> single.operator().apply(delta, next);
                case PipelineStage.Join joinStage -> {
                    rights.put(joinStage.rightTable(),
                            (RecordDelta delta) -> joinStage.join().applyRight(delta, next));
                    yield (RecordDelta delta) -> joinStage.join().applyLeft(delta, next);
                }
            };
        }
        this.leftInput = downstream;
        this.rightInputs = Map.copyOf(rights);
        final Set<String> inputs = new LinkedHashSet<>();
        inputs.add(leftSourceTable);
        inputs.addAll(rights.keySet());
        this.inputTables = Set.copyOf(inputs);
    }

    /** Feed a delta from source table {@code tableId} into the pipeline (a no-op for an unrelated table). */
    public void apply(final String tableId, final RecordDelta delta) {
        if (tableId.equals(leftSourceTable)) {
            leftInput.emit(delta);
            return;
        }
        final OperatorSink right = rightInputs.get(tableId);
        if (right != null) {
            right.emit(delta);
        }
    }

    /** The source tables this pipeline reads (the left source plus every join's right table). */
    public Set<String> inputTables() {
        return inputTables;
    }
}
