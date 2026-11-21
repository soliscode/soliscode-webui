/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.soliscode.webui.common.record.RecordDelta;

/**
 * Runs a virtual table's operator pipeline as an incremental DAG (doc 06 §Virtual table model). The
 * stages form a chain from the {@code sourceTable} through each operator to the output sink; a
 * {@link PipelineStage.Join} stage additionally consumes its right table. Source-table deltas enter via
 * {@link #apply(String, RecordDelta)}, which routes by table id to every input port fed by that table —
 * the chain head (the left source) and/or each join's right input — and the resulting virtual-table
 * deltas flow to the output sink.
 *
 * <p>The wiring is built once, back to front: each stage's emit target is the next stage's input, so a
 * delta threads the whole chain synchronously (fan-out from one operator is fine — each emitted delta
 * runs the rest of the chain in turn). A table that feeds several ports (e.g. it is both the left source
 * and a join's right, or two joins share a right table) is delivered to each port, left source first,
 * then the later stages' ports before the earlier ones (the wiring runs back to front and appends). Not
 * thread-safe — the View Engine evaluates one virtual table on a single thread.
 */
public final class OperatorPipeline {

    private final Map<String, List<OperatorSink>> ports;
    private final Set<String> inputTables;

    /**
     * Wires the stages into the evaluation chain.
     *
     * @param sourceTable the left source table that feeds the chain head
     * @param stages      the stages in pipeline order
     * @param output      receives the virtual table's deltas from the last stage
     */
    public OperatorPipeline(final String sourceTable, final List<PipelineStage> stages,
            final OperatorSink output) {
        Objects.requireNonNull(sourceTable, "sourceTable");
        Objects.requireNonNull(stages, "stages");
        Objects.requireNonNull(output, "output");
        final Map<String, List<OperatorSink>> inputPorts = new LinkedHashMap<>();
        OperatorSink downstream = output;
        // Wire back to front: the last stage emits to the output; each earlier stage emits to the next.
        for (int i = stages.size() - 1; i >= 0; i--) {
            final OperatorSink next = downstream;
            downstream = switch (stages.get(i)) {
                case PipelineStage.Single single -> (RecordDelta delta) -> single.operator().apply(delta, next);
                case PipelineStage.Join joinStage -> {
                    addPort(inputPorts, joinStage.rightTable(),
                            (RecordDelta delta) -> joinStage.join().applyRight(delta, next));
                    yield (RecordDelta delta) -> joinStage.join().applyLeft(delta, next);
                }
                case PipelineStage.Union unionStage -> {
                    // Input 0 is the chain head (the source table, wired below); each additional input feeds a
                    // further port at index 1..N — precedence follows the head-then-additional order.
                    final List<String> additional = unionStage.additionalInputs();
                    for (int j = 0; j < additional.size(); j++) {
                        final int inputIndex = j + 1;
                        addPort(inputPorts, additional.get(j),
                                (RecordDelta delta) -> unionStage.union().applyInput(inputIndex, delta, next));
                    }
                    yield (RecordDelta delta) -> unionStage.union().applyInput(0, delta, next);
                }
            };
        }
        // The head (left source) port is delivered before any join-right port for the same table.
        prependPort(inputPorts, sourceTable, downstream);
        this.ports = Map.copyOf(inputPorts);
        this.inputTables = Set.copyOf(inputPorts.keySet());
    }

    /**
     * Feed a delta from source table {@code tableId} into every port it feeds (a no-op for an unrelated table).
     *
     * @param tableId the source table the delta came from
     * @param delta   the source-table change
     */
    public void apply(final String tableId, final RecordDelta delta) {
        for (final OperatorSink port : ports.getOrDefault(tableId, List.of())) {
            port.emit(delta);
        }
    }

    /**
     * The source tables this pipeline reads (the left source, every join's right table, and every union's
     * additional inputs).
     *
     * @return the table ids, unmodifiable
     */
    public Set<String> inputTables() {
        return inputTables;
    }

    private static void addPort(final Map<String, List<OperatorSink>> ports, final String table,
            final OperatorSink port) {
        ports.computeIfAbsent(table, t -> new ArrayList<>()).add(port);
    }

    private static void prependPort(final Map<String, List<OperatorSink>> ports, final String table,
            final OperatorSink port) {
        ports.computeIfAbsent(table, t -> new ArrayList<>()).add(0, port);
    }
}
